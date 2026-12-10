;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns tokenscript.processor
  "Resolves design tokens whose values reference each other, from one
  token map or an ordered vector of token sets where later sets win.

    (build {\"a\" {:value \"8\"} \"b\" {:value \"{a} * 2\"}} {:config config})
    ;; => {:tokens {\"a\" #Number 8 \"b\" #Number 16} :issues nil :graph {..} :state ..}

    (build [[core-id core-tokens] [dark-id dark-tokens]] {:config config})

  Resolution is a memoized depth first walk over the reference graph:
  a token is resolved by first resolving everything it references, so
  the evaluation order falls out of the recursion and cycles are detected
  by the set of tokens currently being resolved.

  References can point at:

    - another token (`{color.primary}`)
    - a field of a structured token (`{shadow.blur}`), resolved as a
      virtual token of its own
    - a group prefix (`{color}`), which yields a dictionary of the
      expression tokens directly below the prefix
    - a key of a token whose value is a dictionary (`{theme.dark}`)

  Errors never throw: they are stored per token in the issues map as
  `tokenscript.errors` maps, and tokens depending on a failed
  token get a `:processor/dependency-error` describing the chain.

  The returned `:state` supports incremental operations (`create-token`,
  `update-token`, `rename-token`, `delete-token`, `set-sets`,
  `resolve-value`) that only re-parse the changed tokens and only
  re-resolve the tokens that can observe the change. They return new
  states and leave the one they started from unchanged.

  See docs/resolver.md."
  (:require
   [clojure.string :as str]
   [tokenscript.ast :as ast]
   [tokenscript.config :as config]
   [tokenscript.errors :as err]
   [tokenscript.interpreter :as interp]
   [tokenscript.lexer :as lex]
   [tokenscript.parser :as parser]
   [tokenscript.symbols :as sym]
   [tokenscript.token-data :as td]
   [tokenscript.util :as u]
   [tokenscript.validation :as validation]))

;; Issues ---------------------------------------------------------------------
;;
;; The issues of a token are error maps, which make it unusable, and
;; validation warnings (`:tokenscript/issue`, see `validation/type-issues`).

(defn- dependency-error
  "Error for `token-name` caused by its dependency `dep` failing with
  `cause`. Carries the chain of token names down to the failing token
  and the error map of the root cause."
  [token-name dep cause]
  (let [[chain root-cause] (if (= :processor/dependency-error (:code cause))
                             [(into [token-name] (get-in cause [:data :chain]))
                              (get-in cause [:data :cause])]
                             [[token-name dep] cause])]
    (err/error-map :processor/dependency-error
                   {:data {:token-name token-name
                           :chain chain
                           :cause root-cause}})))

(defn- field-error
  "Error of a structured token field, reported on the parent token with
  the field `:path`."
  [error parent field-path]
  (assoc error :token-name parent :path (td/parse-field-path field-path)))

(defn- exception->error
  [e]
  (or (err/->error-map e)
      (err/error-map :processor/unknown-parsing-error {:data (err/cause-data e)})))

;; State ----------------------------------------------------------------------

(defn- evaluate-constants
  [cfg]
  (into {}
        (map (fn [[name raw]]
               [(u/name-key name)
                (if (string? raw)
                  (try
                    (let [{:keys [ast]} (parser/parse raw)
                          result (when ast (interp/interpret ast {:config cfg}))]
                      (cond
                        (nil? result) (sym/data->symbol raw)
                        (string? result) (sym/data->symbol result)
                        :else result))
                    (catch #?(:clj Throwable :cljs :default) _
                      (sym/data->symbol raw)))
                  (sym/data->symbol raw))]))
        (:inline-constants cfg)))

;; Constants depend only on the config, which is shared by every build
;; of an application, so the evaluated symbols of the last config are kept.
(defonce ^:private constants-cache (volatile! nil))

(defn- constant-symbols
  "Symbols for the inline constants of the config, evaluated once per
  config."
  [cfg]
  (let [[cached-cfg symbols] @constants-cache]
    (if (identical? cached-cfg cfg)
      symbols
      (let [symbols (evaluate-constants cfg)]
        (vreset! constants-cache [cfg symbols])
        symbols))))

(defn- mutable-symbol?
  [s]
  (or (sym/list? s) (sym/dictionary? s) (sym/token? s)))

;; State of one build. `prefixes` and `direct-children` stay nil until
;; `ensure-prefix-index`; `cycle-root` is set while the resolution
;; unwinds a cycle. `reverse` is a delay until the first incremental
;; operation needs it, see `reverse-index`.
(defrecord State [config
                  parsers
                  reader             ; token data -> {:value :type :metadata} or an error map
                  writer             ; nil, or (token data, `:tokens` value, issues) -> `:output` entry
                  sets               ; [[set-key {name token-data}]] as given, later sets win
                  tokens             ; name -> token data of the winning set, as given
                  collisions         ; name below a token -> that token, see `split-collisions`
                  data               ; name -> what `reader` returned for it
                  constants          ; `u/name-key` -> symbol
                  mutable-constants? ; constants are copied per evaluation, see `constants-table`
                  parsed             ; name -> {:ast :deps}
                  sub-fields         ; field path -> {:parent :field-path}
                  structured         ; name -> {:fields [[path expr]]}
                  prefixes           ; prefix -> #{member token}
                  direct-children    ; prefix -> #{short name}
                  graph              ; name -> #{dep}
                  reverse            ; dep -> #{name}, the inverse of `graph`
                  resolved           ; name -> symbol | error map
                  cache              ; reference path -> value
                  derived            ; #{group or dictionary key path in `cache`/`resolved`}
                  issues             ; name -> [issue]
                  missing            ; #{reference to no token}
                  visiting           ; #{name being resolved}
                  cycle-root
                  out                ; {:tokens :resolved :issues :graph :output} of the token names, see `result`
                  changed])          ; #{name} whose `out` entries the last operation touched

(defn- initial-state
  [sets tokens collisions {:keys [config parsers reader writer]}]
  (let [constants (constant-symbols config)]
    (map->State
     {:config config
      :parsers parsers
      :reader reader
      :writer writer
      :sets sets
      :tokens tokens
      :collisions collisions
      :data {}
      :constants constants
      ;; checked once per build instead of per token
      :mutable-constants? (boolean (some mutable-symbol? (vals constants)))
      :parsed {}
      :sub-fields {}
      :structured {}
      :graph {}
      :resolved {}
      :cache {}
      :derived #{}
      :issues {}
      :missing #{}
      :visiting #{}})))

;; Two level update of the state, cheaper than `assoc-in` on the hot paths
(defn- put
  [st k name v]
  (assoc st k (assoc (get st k) name v)))

(defn- put-derived
  "`put` for a group or dictionary key entry, which no token owns."
  [st k name v]
  (-> (put st k name v)
      (update :derived conj name)))

(defn- add-issue
  [st name i]
  (put st :issues name (conj (get (:issues st) name []) i)))

(defn- add-error
  "Records an error for a token or sub-field. Sub-field errors are stored
  on their parent with the field path."
  [st name error]
  (if-let [{:keys [parent field-path]} (get (:sub-fields st) name)]
    (add-issue st parent (field-error error parent field-path))
    (add-issue st name error)))

(defn- lint
  "Validates a resolved token value against its registered type."
  [st name value]
  (if (contains? (:sub-fields st) name)
    st
    (if-let [type (get-in st [:data name :type])]
      (reduce (fn [st i] (add-issue st name i))
              st
              (validation/type-issues (:config st) name type value))
      st)))

(defn- resolve-early
  "Stores a value known without evaluation (no-op for seeded values)."
  [st name value]
  (if (contains? (:resolved st) name)
    (update st :graph assoc name #{})
    (-> st
        (put :resolved name value)
        (put :cache name value)
        (lint name value)
        (update :graph assoc name #{}))))

(defn- fail-early
  [st name error]
  (-> st
      (put :resolved name error)
      (add-error name error)
      (update :graph assoc name #{})))

(defn- raw->symbol
  "What `->symbol` makes of a raw token value: a symbol, or the error
  map of what it raises, such as `:symbols/non-finite-number` for a NaN.
  An error in a field of a structured value has the field as `:path`."
  [->symbol]
  (try
    (->symbol)
    (catch #?(:clj Throwable :cljs :default) e
      (exception->error e))))

(defn- fail-raw
  "Fails `name` with the `error` of its raw value. As with `field-error`,
  only the issue has the field `:path` and the token name; `:resolved`,
  which dependents get as their `:cause`, has the error without them."
  [st name error]
  (-> st
      (put :resolved name (dissoc error :path))
      (add-issue name (cond-> error
                        (:path error) (assoc :token-name name)))))

(defn- resolve-raw
  "Resolves `name` to the symbol `->symbol` makes of its raw value, or
  fails it with the error that raises."
  [st name ->symbol]
  (let [v (raw->symbol ->symbol)]
    (if (err/error-map? v)
      (-> st (fail-raw name v) (update :graph assoc name #{}))
      (resolve-early st name v))))

;; Parsing phase --------------------------------------------------------------

(defn- statement-syntax-error?
  "Inline parsing failures caused by statement keywords are retried in
  script mode."
  [e]
  (let [{:keys [code data]} (ex-data e)]
    (or (= :parser/unallowed-inline-syntax code)
        (and (= :parser/unexpected-token code)
             (contains? lex/script-only-statement-keywords (:token data))))))

(defn- try-parse
  "Parses an expression in inline mode, falling back to script mode for
  statements. Returns `{:ast :references}` or `{:error error-map}`."
  [value]
  (try
    (parser/parse value {:mode :inline})
    (catch #?(:clj Throwable :cljs :default) e
      (if (statement-syntax-error? e)
        (try
          (parser/parse value)
          (catch #?(:clj Throwable :cljs :default) e
            {:error (exception->error e)}))
        {:error (exception->error e)}))))

(defn- prefixes-of
  "`\"a.b.c\"` -> `[\"a\" \"a.b\"]`"
  [name]
  (let [parts (str/split name #"\.")]
    (mapv #(str/join "." (take % parts)) (range 1 (count parts)))))

(defn- trim-trailing-dots
  [s]
  (loop [end (count s)]
    (if (and (pos? end) (= "." (subs s (dec end) end)))
      (recur (dec end))
      (subs s 0 end))))

(defn- parent-name
  "Longest of the `prefixes-of` `name` for which `defined?` is true."
  [defined? name]
  (let [trimmed (trim-trailing-dots name)]
    (loop [dot (str/last-index-of trimmed ".")]
      (when dot
        (let [prefix (subs name 0 dot)]
          (if (defined? prefix)
            prefix
            (recur (when (pos? dot) (str/last-index-of trimmed "." (dec dot))))))))))

(defn- index-prefixes
  "Builds `:prefixes` (prefix -> member tokens) and `:direct-children`
  (prefix -> short names) for the parsed expression tokens in one pass.
  The prefixes of a name are those of `prefixes-of`."
  [st]
  (let [parsed (:parsed st)
        [prefixes children]
        (reduce-kv
         (fn [[prefixes children :as acc] name _]
           (if-not (contains? parsed name)
             acc
             (let [trimmed (trim-trailing-dots name)]
               (loop [from 0 prefixes prefixes children children]
                 (if-let [dot (str/index-of trimmed "." from)]
                   (let [prefix (subs name 0 dot)
                         short (subs name (inc dot))
                         prefixes (assoc! prefixes prefix (conj! (or (get prefixes prefix) (transient #{})) name))
                         children (if (str/includes? short ".")
                                    children
                                    (assoc! children prefix (conj! (or (get children prefix) (transient #{})) short)))]
                     (recur (inc dot) prefixes children))
                   [prefixes children])))))
         [(transient {}) (transient {})]
         (:tokens st))
        persist (fn [m] (persistent! (reduce-kv (fn [m k v] (assoc! m k (persistent! v))) (transient {}) (persistent! m))))]
    (assoc st
           :prefixes (persist prefixes)
           :direct-children (persist children))))

(defn- ensure-prefix-index
  "State with `:prefixes` and `:direct-children`. The index is only needed
  for references to a group (`{colors}`) and for incremental updates, so
  builds whose references all name tokens never compute it."
  [st]
  (if (some? (:prefixes st)) st (index-prefixes st)))

;; Parsed values are cached across builds: the result only depends on the
;; text, and an editor resolves the same values again on every set or
;; theme change and on every edit. Entries are immutable data and shared.
(def ^:private max-cached-parses 50000)

(defonce ^:private parse-cache
  #?(:clj (java.util.concurrent.ConcurrentHashMap.)
     :cljs (js/Map.)))

(defn- parse-entry
  [value]
  (let [{:keys [ast references error]} (try-parse value)]
    (if error
      {:error error}
      {:ast ast
       :parsed {:ast ast :deps (vec (sort references))}
       :deps (set references)})))

(defn- cached-parse
  [value]
  (let [cached #?(:clj (.get ^java.util.concurrent.ConcurrentHashMap parse-cache value)
                  :cljs (.get parse-cache value))]
    (if (some? cached)
      cached
      (let [entry (parse-entry value)]
        #?(:clj (let [^java.util.concurrent.ConcurrentHashMap cache parse-cache]
                  (when (>= (.size cache) max-cached-parses) (.clear cache))
                  (.put cache value entry))
           :cljs (do (when (>= (.-size parse-cache) max-cached-parses) (.clear parse-cache))
                     (.set parse-cache value entry)))
        entry))))

(defn- parse-expression
  "Parses `value` for `name` (a token or a sub-field), recording the AST
  and dependencies or the error."
  [st name value]
  (let [{:keys [ast parsed deps error]} (cached-parse value)]
    (cond
      error (fail-early st name error)
      (nil? ast) (resolve-early st name "")
      :else (-> st
                (put :parsed name parsed)
                (update :graph assoc name deps)))))

(defn- parse-structured
  [st name {:keys [value type metadata]}]
  (let [fields (td/string-fields value name (:parsers st))]
    (if (empty? fields)
      (resolve-raw st name #(td/structured->symbol value (or type "unknown") metadata (:parsers st)))
      (let [st (reduce (fn [st [path expr]]
                         (-> st
                             (put :sub-fields path
                                  {:parent name :field-path (let [rest (subs path (count name))]
                                                              (if (str/starts-with? rest ".") (subs rest 1) rest))})
                             (parse-expression path expr)))
                       st
                       fields)]
        (-> st
            (put :structured name {:fields fields})
            (update :graph assoc name (set (map first fields))))))))

(defn- parse-data
  "Parses `name` from `data`, what the reader returned for its token: an
  error map fails the token with it."
  [st name {:keys [value] :as data}]
  (let [st (if (td/valid-token-path? name)
             st
             (add-issue st name (err/error-map :processor/invalid-token-name {:data {:token-name name}})))]
    (cond
      (err/error-map? data) (fail-early st name data)

      (and (string? value) (contains? lex/uninterpreted-keyword-set value))
      (resolve-early st name (sym/string value))

      (number? value) (resolve-raw st name #(sym/number value))
      (boolean? value) (resolve-early st name (sym/boolean value))
      (nil? value) (resolve-early st name (sym/null))
      (or (map? value) (sequential? value)) (parse-structured st name data)
      :else (parse-expression st name (str value)))))

(defn- parse-token
  "Reads and parses the token data `raw` of `name`."
  [st name raw]
  (let [data ((:reader st) raw)]
    (-> st
        (put :data name data)
        (parse-data name data))))

(defn- merge-maps
  [a b]
  (if (< (count a) (count b)) (into b a) (into a b)))

(defn- parse-all
  "Reads and parses every token. Plain expression tokens, the common case,
  only add their AST and dependencies and are collected in transients;
  the others go through `parse-data`."
  [st]
  (let [reader (:reader st)
        [st parsed graph data]
        (reduce-kv
         (fn [[st parsed graph data] name raw]
           (let [d (reader raw)
                 value (when-not (err/error-map? d) (:value d))
                 data (assoc! data name d)
                 entry (when (and (string? value)
                                  (not (contains? lex/uninterpreted-keyword-set value))
                                  (td/valid-token-path? name))
                         (cached-parse value))]
             (if (and entry (nil? (:error entry)) (some? (:ast entry)))
               [st (assoc! parsed name (:parsed entry)) (assoc! graph name (:deps entry)) data]
               ;; a token resolved while parsing is validated then, so its
               ;; read data must be in the state already
               [(parse-data (put st :data name d) name d) parsed graph data])))
         [st (transient {}) (transient {}) (transient {})]
         (:tokens st))]
    (assoc st
           :parsed (merge-maps (:parsed st) (persistent! parsed))
           :graph (merge-maps (:graph st) (persistent! graph))
           :data (merge-maps (:data st) (persistent! data)))))

;; Resolution phase -----------------------------------------------------------

(declare ^:private resolve-name)

(defn- token?
  [st name]
  (contains? (:tokens st) name))

(defn- parent-token
  "Longest token name that is a dot prefix of `path`."
  [st path]
  (parent-name #(token? st %) path))

(defn- resolve-until-cycle
  "Resolves the names of `items` (`name-of` each) in order, stopping when
  one of them closes a cycle through a token being resolved: the names
  after it would be resolved while the cycle unwinds and be taken for
  part of it."
  [st name-of items]
  (reduce (fn [st item]
            (let [st (resolve-name st (name-of item))]
              (if (:cycle-root st) (reduced st) st)))
          st
          items))

(defn- resolve-prefix
  "Resolves the expression tokens directly below `prefix`, the entries of
  the group, and caches them as a dictionary. Tokens further down are
  not part of the value and are left alone."
  [st prefix]
  (let [shorts (sort (get (:direct-children st) prefix))
        st (resolve-until-cycle st #(str prefix "." %) shorts)
        entries (into (sym/value (sym/dictionary nil))
                      (keep (fn [short]
                              (let [path (str prefix "." short)]
                                (when (contains? (:cache st) path)
                                  (let [v (get (:cache st) path)]
                                    [short (sym/clone-if-mutable (sym/data->symbol v))])))))
                      shorts)]
    (if (and (seq entries) (not (:cycle-root st)))
      (put-derived st :cache prefix (sym/dictionary entries))
      st)))

(defn- resolve-virtual-child
  "Resolves `{parent.key}` for a token `parent` whose value is a
  dictionary."
  [st path parent]
  (let [st (resolve-name st parent)
        parent-value (get (:resolved st) parent)]
    (cond
      (contains? (:cache st) path) st

      (err/error-map? parent-value)
      (put-derived st :resolved path (dependency-error path parent parent-value))

      ;; Only direct keys of a dictionary token are reachable, like the
      ;; one level flattening of the other implementations.
      (sym/dictionary? parent-value)
      (let [key (subs path (inc (count parent)))
            v (when-not (str/includes? key ".") (get (sym/value parent-value) key))]
        (if (some? v)
          (put-derived st :cache path (sym/clone-if-mutable v))
          (put-derived st :resolved path (err/error-map :processor/token-not-found {:data {:token-name path}}))))

      :else
      (put-derived st :resolved path (err/error-map :processor/token-not-found {:data {:token-name path}})))))

(defn- dependency-status
  "`[state status]` for a resolved `dep`."
  [st dep]
  (let [v (get (:resolved st) dep)]
    (cond
      ;; still unwinding a cycle: the current token is on it too
      (:cycle-root st) [st :cycle]
      (err/error-map? v) [st v]
      :else [st :ok])))

(defn- ensure-dependency
  "Makes the value of `dep` available in the cache if possible. Returns
  `[state status cycle-root]` where status is `:ok`, `:cycle`, an error
  map or `:missing`, and `cycle-root` is the token being resolved that a
  new cycle leads back to. A group or a key of a token being resolved
  closes a cycle too."
  [st dep]
  (cond
    (contains? (:visiting st) dep)
    [st :cycle dep]

    (or (token? st dep) (contains? (:sub-fields st) dep))
    (dependency-status (resolve-name st dep) dep)

    (contains? (:resolved st) dep)
    (dependency-status st dep)

    :else
    (let [st (ensure-prefix-index st)
          visiting (:visiting st)]
      (if (contains? (:prefixes st) dep)
        (if-let [member (some #(visiting (str dep "." %)) (get (:direct-children st) dep))]
          [st :cycle member]
          (dependency-status (resolve-prefix st dep) dep))
        (if-let [parent (parent-token st dep)]
          (if (contains? visiting parent)
            [st :cycle parent]
            (dependency-status (resolve-virtual-child st dep parent) dep))
          [(update st :missing conj dep) :missing])))))

(defn- constants-table
  "Initial variable table for one evaluation. Mutable constants are copied
  so a script cannot alter them for the next token; immutable ones are
  shared."
  [{:keys [constants mutable-constants?]}]
  (if mutable-constants?
    (into {} (map (fn [[k v]] [k (sym/clone-if-mutable v)])) constants)
    constants))

(defn- interpret-ast
  "Evaluates a parsed token against the current cache. Returns a symbol
  or an error map."
  [st ast]
  (try
    (interp/interpret ast {:references (:cache st)
                           :config (:config st)
                           :table (constants-table st)})
    (catch #?(:clj Throwable :cljs :default) e
      (exception->error e))))

(defn- store-result
  "Records the evaluation result of a token or sub-field."
  [st name result]
  (if (err/error-map? result)
    (-> st
        (put :resolved name result)
        (add-error name result))
    (let [result (if (nil? result) "" result)]
      (-> st
          (put :resolved name result)
          (put :cache name result)
          (lint name result)))))

(defn- circular-error
  [name]
  (err/error-map :processor/circular-dependency {:data {:tokens name}}))

(defn- resolve-parsed
  [st name {:keys [ast deps]}]
  (loop [st st deps deps]
    (if-let [dep (first deps)]
      (let [[st status cycle-root] (ensure-dependency st dep)]
        (case status
          :ok (recur st (rest deps))
          :cycle (-> st
                     (put :resolved name (circular-error name))
                     (add-error name (circular-error name))
                     (cond-> (not (:cycle-root st)) (assoc :cycle-root cycle-root)))
          :missing (let [error (dependency-error name dep (err/error-map :processor/token-not-found {:data {:token-name dep}}))]
                     (-> st (put :resolved name error) (add-error name error)))
          (let [error (dependency-error name dep status)]
            (-> st (put :resolved name error) (add-error name error)))))
      (store-result st name (interpret-ast st ast)))))

(defn- resolve-structured
  [st name {:keys [fields]}]
  (let [st (resolve-until-cycle st first fields)
        failure (some (fn [[path]]
                        (let [v (get (:resolved st) path)]
                          (when (err/error-map? v) v)))
                      fields)]
    (if failure
      (-> st
          (put :resolved name failure)
          (add-issue name failure))
      (let [{:keys [value type metadata]} (get (:data st) name)
            resolved-fields (into {} (map (fn [[path]] [path (get (:resolved st) path)])) fields)
            token (raw->symbol #(td/structured->symbol-with-fields name resolved-fields value (or type "unknown") metadata (:parsers st)))]
        (if (err/error-map? token)
          (fail-raw st name token)
          (store-result st name token))))))

(defn- resolve-name
  "Resolves a token or sub-field by name, memoized in `:resolved`."
  [st name]
  (cond
    (contains? (:resolved st) name) st
    (contains? (:visiting st) name) st
    :else
    (let [st (update st :visiting conj name)
          st (cond
               (contains? (:structured st) name) (resolve-structured st name (get (:structured st) name))
               (contains? (:parsed st) name) (resolve-parsed st name (get (:parsed st) name))
               :else st)
          st (update st :visiting disj name)]
      ;; Every token on a cycle gets its own circular dependency error.
      (if-let [root (:cycle-root st)]
        (if (= root name)
          (assoc st :cycle-root nil)
          st)
        st))))

(defn- resolve-all
  [st]
  (reduce (fn [st name] (resolve-name st name)) st (sort (keys (:tokens st)))))

;; Graph ----------------------------------------------------------------------

(defn reverse-graph
  [graph]
  (reduce-kv (fn [acc node deps]
               (reduce (fn [acc dep] (update acc dep (fnil conj #{}) node)) acc deps))
             {}
             graph))

(defn dependents
  "Tokens transitively depending on `name` (including `name`), and the
  sub graph between them."
  [graph name]
  (let [reverse (reverse-graph graph)
        affected (loop [queue [name] seen #{}]
                   (if-let [current (first queue)]
                     (if (contains? seen current)
                       (recur (rest queue) seen)
                       (recur (into (vec (rest queue)) (remove seen (get reverse current)))
                              (conj seen current)))
                     seen))]
    {:tokens affected
     :subgraph (into {} (map (fn [t] [t (set (filter affected (get graph t #{})))])) affected)}))

;; Sets -----------------------------------------------------------------------
;;
;; The input is an ordered vector of sets, `[[set-key tokens] ..]`; a name
;; defined by several sets takes its data from the last of them. Set keys
;; are opaque, e.g. set ids.

(defn- normalize-sets
  "`tokens` as a vector of sets with string token names. The token data is
  kept as given; the reader interprets it when a token is parsed."
  [tokens]
  (if (map? tokens)
    [[nil (td/string-keys tokens)]]
    (mapv (fn [[k set-tokens]] [k (td/string-keys set-tokens)]) tokens)))

(defn- merge-sets
  [sets]
  (if (= 1 (count sets))
    (second (first sets))
    (reduce (fn [acc [_ set-tokens]] (into acc set-tokens)) {} sets)))

(defn- source-index
  "Index of the last set defining `name`, nil when none does."
  [sets name]
  (loop [i (dec (count sets))]
    (when (>= i 0)
      (if (contains? (second (nth sets i)) name)
        i
        (recur (dec i))))))

(defn- winner
  [sets name]
  (when-let [i (source-index sets name)]
    (get-in sets [i 1 name])))

;; Name collisions ------------------------------------------------------------
;;
;; A token is a leaf of the token tree: no token can be named below it.
;; With a token `a`, a token `a.b` (and `a.b.c`) collides with it. A
;; colliding token is left out of `:tokens` and resolution, so `{a.b}`
;; is a key of `a` as without it, and the result reports it with a
;; `:processor/token-name-collision` issue. Which of the two tokens
;; collides does not depend on the order of the sets.

(defn- split-collisions
  "`[tokens collisions]` for the token data `tokens`: the tokens without
  the names below another token, and those names mapped to the token
  they are below."
  [tokens]
  (reduce-kv (fn [[kept collisions :as acc] name _]
               (if-let [parent (parent-name #(contains? tokens %) name)]
                 [(dissoc kept name) (assoc collisions name parent)]
                 acc))
             [tokens {}]
             tokens))

(defn- names-below
  "The names of `candidates` that have a dot prefix in the set `names`."
  [names candidates]
  (filter (fn [name] (some names (prefixes-of name))) candidates))

(defn- collision-error
  [name parent]
  (err/error-map :processor/token-name-collision {:data {:token-name name :parent parent}}))

;; Building -------------------------------------------------------------------

(defn- select-names
  "`select-keys` for many keys."
  [m names]
  (persistent!
   (reduce (fn [acc name]
             (if-let [entry (find m name)]
               (assoc! acc name (val entry))
               acc))
           (transient {})
           names)))

(defn- read-data
  "What the reader returns for the token `name`, also for a colliding
  token, which is not parsed."
  [st name]
  (if-let [e (find (:data st) name)]
    (val e)
    (when-let [i (source-index (:sets st) name)]
      ((:reader st) (get-in (:sets st) [i 1 name])))))

(defn- out-value
  "`:tokens` entry of `name`: its symbol, or the read value when it failed."
  [st name]
  (let [v (get (:resolved st) name)]
    (if (err/error-map? v) (get-in st [:data name :value]) v)))

(defn- out-entry
  "`:output` entry of `name`: what the writer makes of its token."
  [st name]
  ((:writer st) (get (:tokens st) name) (out-value st name) (get (:issues st) name)))

(defn- add-collision
  "Public maps `out` with the colliding token `name`: its read value and
  its collision error."
  [out st name]
  (let [error (collision-error name (get (:collisions st) name))
        value (:value (read-data st name))]
    (cond-> (-> out
                (update :tokens assoc name value)
                (update :resolved assoc name error)
                (update :issues assoc name [error])
                (update :graph dissoc name))
      (:writer st) (update :output assoc name ((:writer st) (winner (:sets st) name) value [error])))))

(defn- build-out
  "The public maps of a result, for every token name."
  [st]
  (let [tokens (:tokens st)
        names (keys tokens)
        resolved (:resolved st)
        map-names (fn [f] (persistent! (reduce (fn [acc name] (assoc! acc name (f st name))) (transient {}) names)))
        ;; Without composite sub-fields or failed virtual children the
        ;; resolved map and the graph hold exactly the token names and are
        ;; reused instead of copied.
        exact? (and (empty? (:sub-fields st))
                    (= (count resolved) (count tokens))
                    (every? #(contains? tokens %) (keys resolved)))
        out (cond-> {:tokens (if exact?
                               (reduce-kv (fn [acc name v]
                                            (if (err/error-map? v) (assoc acc name (out-value st name)) acc))
                                          resolved
                                          resolved)
                               (map-names out-value))
                     :resolved (if exact? resolved (select-names resolved names))
                     :issues (select-names (:issues st) names)
                     :graph (if exact? (:graph st) (select-names (:graph st) names))}
              (:writer st) (assoc :output (map-names out-entry)))]
    (reduce #(add-collision %1 st %2) out (keys (:collisions st)))))

(defn- sync-entry
  "`m` with the entry of `name` in `src`, or without `name`."
  [m src name]
  (if-let [e (find src name)]
    (assoc m name (val e))
    (dissoc m name)))

(defn- patch-out
  "State with the public maps updated for `names`, the token names an
  operation touched, instead of building them again."
  [st names]
  (let [tokens (:tokens st)
        writer? (some? (:writer st))]
    (update st :out
            (fn [out]
              (reduce (fn [out name]
                        (cond
                          (contains? tokens name)
                          (cond-> (-> out
                                      (update :tokens assoc name (out-value st name))
                                      (update :resolved sync-entry (:resolved st) name)
                                      (update :issues sync-entry (:issues st) name)
                                      (update :graph sync-entry (:graph st) name))
                            writer? (update :output assoc name (out-entry st name)))

                          (contains? (:collisions st) name)
                          (add-collision out st name)

                          :else
                          (cond-> (-> out
                                      (update :tokens dissoc name)
                                      (update :resolved dissoc name)
                                      (update :issues dissoc name)
                                      (update :graph dissoc name))
                            writer? (update :output dissoc name))))
                      out
                      names)))))

(defn- result
  [{:keys [out changed] :as st}]
  (cond-> {:tokens (:tokens out)
           :resolved (:resolved out)
           :issues (not-empty (:issues out))
           :graph (:graph out)
           :state st}
    (:writer st) (assoc :output (:output out))
    changed (assoc :changed changed)))

(defn- run
  [sets opts]
  (let [[tokens collisions] (split-collisions (merge-sets sets))
        st (parse-all (initial-state sets tokens collisions opts))
        graph (:graph st)
        st (-> st
               (assoc :reverse (delay (reverse-graph graph)))
               (resolve-all))]
    (result (assoc st :out (build-out st)))))

(defn build
  "Resolves token data, `{name {:value .. :type .. :metadata ..}}`, or an
  ordered vector of sets of it, `[[set-key tokens] ..]`, where a token
  defined by several sets is taken from the last one. Options:

    :config         interpreter config (default `config/make-config`)
    :object-parsers parsers for atomic structured values
    :token-reader   function of the token data as given to
                    `{:value .. :type .. :metadata ..}`, or to an error map
                    that fails the token (default `token-data/normalize`)
    :token-writer   function of the token data as given, its `:tokens`
                    value and its issues (nil when clean) to the entry of
                    the token in `:output` (default none, no `:output`)

  The token data is kept as given and read when a token is parsed, so a
  caller can pass its own records and the reader runs only for the tokens
  an operation parses. Likewise the writer runs only for the tokens an
  operation changed; every other `:output` entry is the previous object.

  Returns `{:tokens :resolved :issues :graph :state}` where `:tokens` maps
  names to resolved symbols (or the read value for failed tokens),
  `:resolved` maps names to symbols or error maps, `:issues` maps names to
  vectors of issues (nil when clean), and `:graph` is the dependency
  graph. With a writer it adds `:output`, names to what the writer
  returned. The results of the incremental operations add `:changed`."
  ([tokens] (build tokens nil))
  ([tokens {:keys [config object-parsers token-reader token-writer]}]
   (run (normalize-sets tokens)
        {:config (or config (config/make-config))
         :parsers (or object-parsers td/default-object-parsers)
         :reader (or token-reader td/normalize)
         :writer token-writer})))

;; Incremental operations -----------------------------------------------------
;;
;; An operation changes the data of some names in the sets and re-resolves
;; what can observe the change: the changed names and, through the reverse
;; graph, the tokens referencing them, a group above them (`{color}`) or a
;; key below them (`{theme.dark}`). Every other value is kept.

(defn- reverse-index
  [st]
  (let [r (:reverse st)]
    (if (delay? r) @r r)))

(defn- set-index
  [sets set-key]
  (or (first (keep-indexed (fn [i [k]] (when (= k set-key) i)) sets))
      (err/raise :processor/token-set-not-found {:data {:set-name (str set-key)}})))

(defn- last-set
  [sets]
  (if (seq sets)
    (dec (count sets))
    (err/raise :processor/token-set-not-found {:data {:set-name "(no sets)"}})))

(defn- target-set
  "Index of the set an operation on `name` applies to: the `:set` option,
  else the set `name` is taken from, else the last set."
  [sets name opts]
  (if (contains? opts :set)
    (set-index sets (:set opts))
    (or (source-index sets name) (last-set sets))))

(defn- field-names
  [st name]
  (map first (get-in st [:structured name :fields])))

(defn- disj-reverse
  [rev dep node]
  (let [nodes (disj (get rev dep) node)]
    (if (empty? nodes) (dissoc rev dep) (assoc rev dep nodes))))

(defn- remove-node
  "State without the parse and resolution data of `name` and its fields."
  [st name]
  (reduce (fn [st node]
            (-> st
                (assoc :reverse (reduce #(disj-reverse %1 %2 node) (:reverse st) (get (:graph st) node)))
                (update :graph dissoc node)
                (update :parsed dissoc node)
                (update :data dissoc node)
                (update :sub-fields dissoc node)
                (update :resolved dissoc node)
                (update :cache dissoc node)
                (update :issues dissoc node)))
          (update st :structured dissoc name)
          (cons name (field-names st name))))

(defn- add-edges
  [st name]
  (reduce (fn [st node]
            (assoc st :reverse (reduce (fn [rev dep] (update rev dep (fnil conj #{}) node))
                                       (:reverse st)
                                       (get (:graph st) node))))
          st
          (cons name (field-names st name))))

(defn- parse-name
  "Parses `name` from its current token data, after `remove-node`."
  [st name]
  (if (contains? (:tokens st) name)
    (-> st (parse-token name (get (:tokens st) name)) (add-edges name))
    st))

(defn- reparse
  "Parses `name` again from its current token data."
  [st name]
  (parse-name (remove-node st name) name))

(defn- keys-below
  "Reverse graph keys that are neither tokens nor fields (groups, keys of
  dictionary tokens, missing tokens) by each dot prefix."
  [st]
  (reduce (fn [acc k]
            (if (or (token? st k) (contains? (:sub-fields st) k))
              acc
              (reduce #(update %1 %2 (fnil conj []) k) acc (prefixes-of k))))
          {}
          (keys (:reverse st))))

(defn- dirty-names
  "`seeds` and every name that can observe a change of them."
  [st seeds]
  (let [rev (:reverse st)
        below (delay (keys-below st))
        observers (fn [name]
                    (concat (get rev name)
                            (mapcat #(get rev %) (prefixes-of name))
                            (mapcat #(get rev %) (get @below name))
                            (field-names st name)))]
    (loop [todo (vec seeds) seen (set seeds)]
      (if-let [name (peek todo)]
        (let [new (remove seen (observers name))]
          (recur (into (pop todo) new) (into seen new)))
        seen))))

(defn- reset-name
  "Drops the resolution of `name`, keeping its invalid name issue."
  [st name]
  (let [st (-> st
               (update :resolved dissoc name)
               (update :cache dissoc name)
               (update :issues dissoc name))]
    (if (td/valid-token-path? name)
      st
      (add-issue st name (err/error-map :processor/invalid-token-name {:data {:token-name name}})))))

(defn- drop-derived
  [{:keys [derived] :as st}]
  (assoc st
         :cache (apply dissoc (:cache st) derived)
         :resolved (apply dissoc (:resolved st) derived)
         :derived #{}))

(defn- apply-changes
  "State with the token data `tokens`, re-resolving the `changed` names
  and the names observing them. `:changed` holds the token names whose
  result entries were updated."
  [st tokens changed]
  (if (empty? changed)
    (assoc st :tokens tokens :changed #{})
    (let [st (-> (drop-derived st)
                 (assoc :reverse (reverse-index st)))
          parsed-tokens #(filterv (fn [name] (and (token? % name) (contains? (:parsed %) name))) changed)
          parsed-before (parsed-tokens st)
          old-fields (mapcat #(field-names st %) changed)
          ;; Everything is removed before anything is parsed: a changed
          ;; name can be a field of another one, `s.blur` of `s` when the
          ;; token `s.blur` collides with a new `s`.
          st (as-> (assoc st :tokens tokens) st
               (reduce remove-node st changed)
               (reduce parse-name st changed))
          dirty (dirty-names st (concat changed old-fields (mapcat #(field-names st %) changed)))
          changed? (set changed)
          ;; Structured tokens are parsed again to get fresh fields
          restructured (filter #(and (contains? (:structured st) %) (not (changed? %))) dirty)
          st (reduce reparse st restructured)
          fresh (into changed? (concat restructured (mapcat #(field-names st %) restructured)))
          st (reduce reset-name st (filter #(and (contains? (:parsed st) %) (token? st %) (not (fresh %))) dirty))
          membership-changed? (not= parsed-before (parsed-tokens st))]
      (-> (cond-> st
            membership-changed? (assoc :prefixes nil :direct-children nil))
          (as-> st (reduce resolve-name st (sort dirty)))
          (as-> st (let [old (get-in st [:out :resolved])
                         touched (into #{}
                                       (filter #(or (contains? (:tokens st) %) (contains? old %)))
                                       dirty)]
                     (-> st (patch-out touched) (assoc :changed touched))))))))

(defn- defined?
  "Whether the sets of `st` define `name`, colliding or not."
  [st name]
  (or (contains? (:tokens st) name) (contains? (:collisions st) name)))

(defn- change
  "`[state changed?]` for `sets` in which the data of `names` may have
  changed. A name that appears or disappears can make the names below it
  collide or stop colliding, so they are looked at too."
  [st sets names]
  (let [old (:tokens st)
        old-collisions (:collisions st)
        in-sets? #(some? (source-index sets %))
        appeared (into #{} (filter #(not= (defined? st %) (in-sets? %))) names)
        ;; a name given twice would be resolved twice, with its issues
        names (into [] (distinct) (cond-> names
                                    (seq appeared) (concat (names-below appeared (concat (keys old) (keys old-collisions))))))
        [tokens collisions]
        (reduce (fn [[tokens collisions] name]
                  (if-let [i (source-index sets name)]
                    (if-let [parent (parent-name in-sets? name)]
                      [(dissoc tokens name) (assoc collisions name parent)]
                      [(assoc tokens name (get-in sets [i 1 name])) (dissoc collisions name)])
                    [(dissoc tokens name) (dissoc collisions name)]))
                [old old-collisions]
                names)
        changed (filterv #(or (not= (contains? old %) (contains? tokens %))
                              (not= (get old %) (get tokens %)))
                         names)
        ;; Colliding tokens are not resolved, so `apply-changes` does not
        ;; see a colliding token deleted, edited or below another token
        ;; now: their result entries are patched here.
        collided (filterv #(and (or (contains? old-collisions %) (contains? collisions %))
                                (or (not= (get old-collisions %) (get collisions %))
                                    (not= (winner (:sets st) %) (winner sets %))))
                          names)
        st (apply-changes (assoc st :sets sets :collisions collisions) tokens changed)]
    [(cond-> st
       (seq collided) (-> (patch-out collided) (update :changed into collided)))
     (seq changed)]))

(defn- dependents-graph
  "Dependency graph between `name` and the tokens transitively depending
  on it."
  [st name]
  (let [rev (reverse-index st)
        graph (:graph st)
        affected (loop [todo [name] seen #{name}]
                   (if-let [current (peek todo)]
                     (let [new (remove seen (get rev current))]
                       (recur (into (pop todo) new) (into seen new)))
                     seen))]
    (into {} (map (fn [t] [t (into #{} (filter affected) (get graph t))])) affected)))

(defn- ensure-token
  [st name]
  (when-not (defined? st name)
    (err/raise :processor/token-not-found {:data {:token-name name}})))

(defn create-token
  "Adds the token `name` to the `:set` of `opts`, the last set by default.
  Returns the build result with `:dependents`, the dependency graph
  between `name` and the tokens depending on it."
  ([st name data] (create-token st name data nil))
  ([st name data opts]
   (let [name (str/trim name)
         sets (:sets st)
         i (if (contains? opts :set) (set-index sets (:set opts)) (last-set sets))
         _ (when (contains? (get-in sets [i 1]) name)
             (err/raise :processor/token-already-exists {:data {:token-name name}}))
         [st changed?] (change st (assoc-in sets [i 1 name] data) [name])]
     (assoc (result st) :dependents (if changed? (dependents-graph st name) {})))))

(defn update-token
  "Sets the data of the token `name` in the `:set` of `opts`, by default
  the set it is taken from, adding it when missing. Returns the build
  result with `:dependents`; it is empty when a later set overrides the
  token."
  ([st name data] (update-token st name data nil))
  ([st name data opts]
   (let [name (str/trim name)
         sets (:sets st)
         i (target-set sets name opts)
         [st changed?] (change st (assoc-in sets [i 1 name] data) [name])]
     (assoc (result st) :dependents (if changed? (dependents-graph st name) {})))))

(defn- renamed-reference
  "The reference `ref` with the tokens of `renames`, `{name new-name}`,
  renamed: a reference to one of them, or to a field or key of it. Nil
  when `ref` references none of them, also when it references a token of
  its own below a renamed name (`{a.x}`, `{typo.h.fontSize}` with a token
  `typo.h`, when renaming `a` or `typo`). Looks up the `.` and `[` prefixes
  of `ref`, longest first, up to the first token, so the cost does not
  grow with `renames`."
  [defined? renames ref]
  (if-some [new-name (get renames ref)]
    new-name
    (when-not (defined? ref)
      (loop [i (dec (count ref))]
        (when (pos? i)
          (let [c (nth ref i)]
            (if (or (= c \.) (= c \[))
              (let [prefix (subs ref 0 i)]
                (if-some [new-name (get renames prefix)]
                  (str new-name (subs ref i))
                  (when-not (defined? prefix)
                    (recur (dec i)))))
              (recur (dec i)))))))))

(defn- rewritable-parse
  "The AST and references of `value` for a rewrite. A value that does not
  parse is read tolerantly, so its references still follow a rename."
  [value]
  (when (str/includes? value "{")
    (let [entry (cached-parse value)]
      (if (:error entry)
        (try
          (let [{:keys [ast references]} (parser/parse value {:mode :inline :tolerant? true})]
            {:ast ast :deps references})
          (catch #?(:clj Throwable :cljs :default) _ nil))
        entry))))

(defn- rename-in-value
  "Updates the references in `value` to the tokens of `renames` (see
  `renamed-reference`), also inside structured values. Nil when `value`
  has none."
  [defined? renames value]
  (letfn [(walk [v]
            (cond
              (string? v)
              (let [{:keys [ast deps]} (rewritable-parse v)
                    refs (into {} (keep #(some->> (renamed-reference defined? renames %) (vector %))) deps)]
                (when (seq refs) (ast/rename-references v ast refs)))

              (map? v)
              (let [m (reduce-kv (fn [m k x] (if-let [x' (walk x)] (assoc m k x') m)) v v)]
                (when-not (identical? m v) m))

              (sequential? v)
              (let [xs (mapv walk v)]
                (when (some some? xs) (mapv #(or %1 %2) xs v)))

              :else nil))]
    (walk value)))

(defn- references-any?
  "Whether `value` references one of the tokens of `matches`, `{name
  name}`, or a field or key of it (see `renamed-reference`)."
  [defined? matches value]
  (cond
    (string? value) (boolean (some #(renamed-reference defined? matches %) (:deps (rewritable-parse value))))
    (map? value) (boolean (some #(references-any? defined? matches %) (vals value)))
    (sequential? value) (boolean (some #(references-any? defined? matches %) value))
    :else false))

(defn- scope-definitions
  "`[set-index set-key token-name data]` of the definitions in `scope`:
  `:visible` the visible definition of every token, `:all` every
  definition of every set, a collection of set keys every definition of
  those sets."
  [sets scope]
  (let [in-scope? (case scope
                    :visible (fn [j _ n] (= j (source-index sets n)))
                    :all (constantly true)
                    (if (coll? scope)
                      (let [in? (set scope)]
                        (doseq [k in?] (set-index sets k))
                        (fn [_ k _] (contains? in? k)))
                      (err/raise :processor/invalid-scope {:data {:scope scope}})))]
    (for [[j [k tokens]] (map-indexed vector sets)
          [n data] tokens
          :when (in-scope? j k n)]
      [j k n data])))

(defn- reference-rewrites
  "`{[set-index token-name] value}`: the token values of the definitions
  in `scope` (see `scope-definitions`) with their references to the tokens
  of `renames` (`{name new-name}`) renamed. `(value-of set-index
  token-name data)` is the value of a definition, `defined?` tells the
  names of the sets."
  [sets defined? renames scope value-of]
  (let [renames (into {} (remove (fn [[n n']] (= n n'))) renames)]
    (if (empty? renames)
      {}
      (into {}
            (keep (fn [[j _ n data]]
                    (when-let [value (some->> (value-of j n data) (rename-in-value defined? renames))]
                      [[j n] value])))
            (scope-definitions sets scope)))))

(defn- state-value
  "The value of a definition as `st` reads it, for `reference-rewrites`.
  The visible definitions are read already."
  [st]
  (fn [j n data]
    (let [read (if (= j (source-index (:sets st) n)) (get (:data st) n) ((:reader st) data))]
      (when-not (err/error-map? read) (:value read)))))

(defn- lookup
  "What `reference-updates` and `referencing-tokens` read from their
  arguments: the sets, the names they define and the value of a
  definition."
  [tokens {:keys [token-reader token-value]}]
  (let [sets (normalize-sets tokens)
        names (merge-sets sets)
        read (or token-reader td/normalize)]
    {:sets sets
     :defined? #(contains? names %)
     :value-of (if token-value
                 (fn [_ _ data] (token-value data))
                 (fn [_ _ data]
                   (let [r (read data)]
                     (when-not (err/error-map? r) (:value r)))))}))

(defn reference-updates
  "The token values of `tokens`, token data or sets of it as `build`
  takes them, whose references follow the renames in `renames`, `{name
  new-name}`, by set key and token name: `{[set-key token-name] value}`.
  Nothing is resolved: the references are the ones each value parses to.
  All renames are applied at once, so renaming `a` to `b` and `b` to `c`
  sends the references to `a` to `b`. Options:

    :scope         the definitions looked into: `:visible` (default) the
                   visible definition of every token, `:all` every
                   definition of every set, or a collection of set keys
                   every definition of those sets
    :token-reader  as for `build`
    :token-value   the value of token data to rewrite, for callers keeping
                   their own records (default: the value the reader
                   returns)

  The names do not have to be tokens of the sets, so references can follow
  a rename made in the caller's records first. A caller writes the values
  into its records and passes its sets to `set-sets`."
  ([tokens renames] (reference-updates tokens renames nil))
  ([tokens renames opts]
   (let [{:keys [sets defined? value-of]} (lookup tokens opts)
         renames (into {} (map (fn [[n n']] [(str/trim n) (str/trim n')])) renames)]
     (update-keys (reference-rewrites sets defined? renames (or (:scope opts) :visible) value-of)
                  (fn [[j n]] [(first (nth sets j)) n])))))

(defn referencing-tokens
  "The definitions of `tokens` whose values reference one of the tokens
  `names`, or a field or key of it, as `#{[set-key token-name]}`: the ones
  a rename of these tokens rewrites. Takes the options of
  `reference-updates`."
  ([tokens names] (referencing-tokens tokens names nil))
  ([tokens names opts]
   (let [{:keys [sets defined? value-of]} (lookup tokens opts)
         matches (into {} (map (fn [n] (let [n (str/trim n)] [n n]))) names)]
     (into #{}
           (keep (fn [[j k n data]]
                   (when (some->> (value-of j n data) (references-any? defined? matches))
                     [k n])))
           (scope-definitions sets (or (:scope opts) :visible))))))

(defn group-renames
  "The renames, `{name new-name}`, that move the tokens of `names` in the
  group `group`, a dot path (`\"color.primary\"`), to `new-group`. A token
  named like the group moves too; a name that only starts like it
  (`color.primary-dark`) stays."
  [names group new-group]
  (let [group (str/trim group)
        new-group (str/trim new-group)
        prefix (str group ".")]
    (into {}
          (keep (fn [name]
                  (cond
                    (= name group) [name new-group]
                    (str/starts-with? name prefix) [name (str new-group (subs name (count group)))])))
          names)))

(defn- clean-renames
  [renames]
  (into [] (comp (map (fn [[n n']] [(some-> n str/trim) (str/trim n')]))
                 (remove (fn [[n n']] (= n n'))))
        renames))

(defn- below-index
  "`{prefix name}`: for every dot prefix of the names `after`, the
  smallest of them below it, so the JVM and ClojureScript pick the same
  one whatever the order of `after`."
  [after]
  (persistent!
   (reduce (fn [idx n]
             (loop [idx idx
                    dot (str/index-of n ".")]
               (if dot
                 (let [prefix (subs n 0 dot)
                       kept (get idx prefix)]
                   (recur (if (and kept (neg? (compare kept n))) idx (assoc! idx prefix n))
                          (str/index-of n "." (inc dot))))
                 idx)))
           (transient {})
           after)))

(defn- name-collisions
  "The errors of the renames `renames`, `[[name new-name] ..]`: a new name
  in `taken` or given twice, or a new name below or above another of
  `after`, the names defined once the renames are made."
  [taken after renames]
  (let [times (frequencies (map second renames))
        below (below-index after)]
    (into []
          (comp (mapcat (fn [[_ new-name]]
                          [(when (or (contains? taken new-name) (< 1 (get times new-name)))
                             (err/error-map :processor/token-already-exists {:data {:token-name new-name}}))
                           (when-let [parent (parent-name after new-name)]
                             (err/error-map :processor/token-name-collision {:data {:token-name new-name :parent parent}}))
                           (when-let [n (get below new-name)]
                             (err/error-map :processor/token-name-collision {:data {:token-name n :parent new-name}}))]))
                (remove nil?)
                (distinct))
          renames)))

(defn- set-rename-collisions
  "`name-collisions` of `renames` made in the set at `i`: a new name is
  taken when that set keeps it, and collides with the names of every set,
  so an old name another set still defines keeps counting."
  [sets i renames]
  (let [sets (update-in sets [i 1] #(apply dissoc % (map first renames)))]
    (name-collisions (set (keys (get-in sets [i 1])))
                     (into (set (keys (merge-sets sets))) (map second) renames)
                     renames)))

(defn- collision-sets
  "The sets whose names count for collisions: all of them for `:all`, else
  those of the set keys of `scope` and of `also`."
  [sets scope also]
  (cond
    (= :all scope) sets

    (coll? scope)
    (let [in? (into (set also) scope)]
      (doseq [k scope] (set-index sets k))
      (filterv (fn [[k]] (contains? in? k)) sets))

    :else (err/raise :processor/invalid-scope {:data {:scope scope}})))

(defn rename-collisions
  "Why the renames `renames` can not be made in `tokens`, token data or
  sets of it as `build` takes them: a new name another token keeps
  (`:processor/token-already-exists`), or one below a token or above other
  tokens (`:processor/token-name-collision`). Empty when they can. With
  `:set`, the renames are made in that set: a name is taken only when that
  set keeps it, while collisions count the other sets too. Without it the
  sets count as one. `:scope`, `:all` (default) or set keys, limits the
  sets that count. `renames` is a map or `[name new-name]` pairs; a nil
  name adds a token, as when copying tokens."
  ([tokens renames] (rename-collisions tokens renames nil))
  ([tokens renames opts]
   (let [set? (contains? opts :set)
         sets (collision-sets (normalize-sets tokens) (:scope opts :all) (when set? [(:set opts)]))
         renames (clean-renames renames)]
     (if set?
       (set-rename-collisions sets (set-index sets (:set opts)) renames)
       (let [kept (reduce disj (set (keys (merge-sets sets))) (map first renames))]
         (name-collisions kept (into kept (map second) renames) renames))))))

(defn rename-token
  "Renames the token `name` to `new-name` in the `:set` of `opts`, by
  default the set it is taken from. When that definition is the visible
  one, a definition of `name` it shadowed becomes visible. The references
  to `name` break unless `:update-references` rewrites them: `:visible` in
  the visible definitions, `:all` in every definition of every set, or a
  collection of set keys in every definition of those sets (see Renaming
  in docs/resolver.md). It refuses what `rename-collisions` reports for
  its set, so also a name below `name` while another set still defines
  it, and the option `:update-references?` it took before
  `:update-references`. Returns the build result with `:dependents`."
  ([st name new-name] (rename-token st name new-name nil))
  ([st name new-name {:keys [update-references] :as opts}]
   (when (contains? opts :update-references?)
     (err/raise :processor/removed-option {:data {:option :update-references?
                                                  :replacement :update-references}}))
   (let [name (str/trim name)
         new-name (str/trim new-name)
         _ (ensure-token st name)
         sets (:sets st)
         i (target-set sets name opts)]
     (when-not (contains? (get-in sets [i 1]) name)
       (err/raise :processor/token-not-found {:data {:token-name name}}))
     (if (= name new-name)
       (assoc (result (assoc st :changed #{})) :dependents (dependents-graph st name))
       (do
         (when-let [e (first (set-rename-collisions sets i [[name new-name]]))]
           (err/raise (:code e) {:data (:data e)}))
         (let [rewrites (if (and update-references (= i (source-index sets name)))
                          (reference-rewrites sets #(defined? st %) {name new-name} update-references (state-value st))
                          {})
               sets (reduce-kv (fn [sets [j n] value]
                                 (when-not (identical? (:reader st) td/normalize)
                                   (err/raise :processor/token-not-updatable {:data {:token-name n}}))
                                 (update-in sets [j 1 n] td/assoc-value value))
                               sets
                               rewrites)
               ;; taken after the rewrites: a self-reference is renamed in it
               data (get-in sets [i 1 name])
               sets (-> sets
                        (update-in [i 1] dissoc name)
                        (assoc-in [i 1 new-name] data))
               names (into [name new-name] (map second) (keys rewrites))
               [st _] (change st sets names)]
           (assoc (result st) :dependents (dependents-graph st new-name))))))))

(defn delete-token
  "Removes the token `name` from the `:set` of `opts`, by default the set
  it is taken from. Returns the build result with `:dependents`, the
  graph of the tokens that depended on it."
  ([st name] (delete-token st name nil))
  ([st name opts]
   (let [name (str/trim name)
         _ (ensure-token st name)
         sets (:sets st)
         i (target-set sets name opts)
         _ (when-not (contains? (get-in sets [i 1]) name)
             (err/raise :processor/token-not-found {:data {:token-name name}}))
         [st' changed?] (change st (update-in sets [i 1] dissoc name) [name])]
     (assoc (result st')
            :dependents (if changed?
                          (-> (dependents-graph st name)
                              (dissoc name)
                              (update-vals #(disj % name)))
                          {})))))

(defn- changed-names
  "Names whose data is not the same object in the set maps `a` and `b`."
  [a b]
  (-> []
      (into (remove #(when-let [e (find a %)] (identical? (val e) (get b %)))) (keys b))
      (into (remove #(contains? b %)) (keys a))))

(defn- candidate-names
  "Names whose winning data can differ between the sets `old` and `new`:
  the names of the sets added or removed and the changed names of the
  sets whose map is not the same object. Sets kept in the same order are
  not looked into. When sets moved relative to each other or a set key
  repeats, every name."
  [old old-by-key new]
  (let [new-by-key (into {} new)
        order (fn [sets other] (into [] (comp (map first) (filter #(contains? other %))) sets))]
    (if (or (not= (count old-by-key) (count old))
            (not= (count new-by-key) (count new))
            (not= (order old new-by-key) (order new old-by-key)))
      (into #{} (mapcat (comp keys second)) (concat old new))
      (-> #{}
          (into (mapcat (fn [[k tokens]]
                          (if-let [e (find old-by-key k)]
                            (when-not (identical? (val e) tokens) (changed-names (val e) tokens))
                            (keys tokens))))
                new)
          (into (mapcat (fn [[k tokens]] (when-not (contains? new-by-key k) (keys tokens))))
                old)))))

(defn set-sets
  "Replaces the sets, as `build` takes them, e.g. for a theme switch or an
  edit. A set whose map is the same object as before is not looked into;
  in the others only the token data that is not the same object counts as
  changed. Re-resolves only what the changed names can reach. Returns the
  build result with `:changed`."
  [st sets]
  (let [old (:sets st)
        old-by-key (into {} old)
        sets (mapv (fn [[k tokens]]
                     (let [prev (get old-by-key k)]
                       [k (if (identical? tokens prev) prev (td/string-keys tokens))]))
                   (if (map? sets) [[nil sets]] sets))
        [st _] (change st sets (candidate-names old old-by-key sets))]
    (result st)))

(defn resolve-value
  "Evaluates the expression `value` against the resolved tokens without
  changing the state. Returns `{:value symbol-or-nil :issues [..]}`. With
  `:type`, the value is validated as that token type."
  ([st value] (resolve-value st value nil))
  ([st value {:keys [type]}]
   (if (or (nil? value) (= value ""))
     {:value nil :issues []}
     (let [text (str value)
           parsed (try
                    (parser/parse text)
                    (catch #?(:clj Throwable :cljs :default) e
                      (if (err/language-error? e) {:error (err/->error-map e)} (throw e))))]
       (cond
         (:error parsed) {:value nil :issues [(:error parsed)]}
         (nil? (:ast parsed)) {:value text :issues []}
         :else
         (let [result (interpret-ast st (:ast parsed))]
           (if (err/error-map? result)
             {:value nil :issues [result]}
             {:value result
              :issues (if type
                        (validation/type-issues (:config st) "__preview__" type result)
                        [])})))))))

;; Result helpers -------------------------------------------------------------

(defn source
  "Key of the set the token `name` is taken from."
  [res name]
  (let [sets (get-in res [:state :sets])]
    (some->> (source-index sets name) (nth sets) (first))))

(defn metadata
  "`:metadata` the reader returned for the token `name`."
  [res name]
  (:metadata (read-data (:state res) name)))

(defn input
  "Token data the token `name` is taken from, as given: the data of the
  last set defining it."
  [res name]
  (winner (get-in res [:state :sets]) name))

(defn affected-tokens
  "Token names in the `:dependents` graph of an operation result."
  [res]
  (set (keys (:dependents res))))

(defn broken-references
  "Tokens whose issues include a missing token or dependency error."
  [res]
  (into #{}
        (keep (fn [[name issues]]
                (when (some #(and (err/error-map? %)
                                  (contains? #{:processor/token-not-found :processor/dependency-error} (:code %)))
                            issues)
                  name)))
        (:issues res)))

(defn modified-dependents
  "Affected tokens whose resolved value differs from `old-tokens`."
  [old-tokens res]
  (into #{}
        (filter (fn [name] (not= (get old-tokens name) (get-in res [:tokens name]))))
        (affected-tokens res)))

(defn token-error
  "First error issue of a token, or nil."
  [res name]
  (some #(when (err/error-map? %) %) (get-in res [:issues name])))

(defn issue-with-code?
  "Whether any token (or `name` when given) has an issue with `code`."
  ([res code] (some (fn [[_ issues]] (some #(= code (:code %)) issues)) (:issues res)))
  ([res name code] (some #(= code (:code %)) (get-in res [:issues name]))))

(defn tokens-with-issues
  [res]
  (set (keys (:issues res))))

(defn errors
  "Map of token name to the first error of each failed token."
  [res]
  (into {} (keep (fn [[name _]] (when-let [e (token-error res name)] [name e]))) (:issues res)))

;; Output ---------------------------------------------------------------------

(defn tokens->data
  "Converts the `:tokens` of a result to plain data (`sym/->data`)."
  ([res] (tokens->data res nil))
  ([res opts]
   (update-vals (:tokens res) #(if (sym/symbol? %) (sym/->data % opts) %))))

(defn tokens->strings
  "Converts the `:tokens` of a result to their string form."
  [res]
  (let [cfg (get-in res [:state :config])]
    (update-vals (:tokens res) #(sym/->string-result % cfg))))
