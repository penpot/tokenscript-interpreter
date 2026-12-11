;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns tokenscript.config
  "Interpreter configuration: an immutable `Config` record holding the
  schema registries and language options.

    language-options  {:max-iterations 1000}
    colors            color registry
    units             unit registry
    functions         function registry
    tokens            token type registry
    inline-constants  {name value}

  Build one with `make-config` and extend it with `register-schemas`."
  (:require
   [clojure.walk :as walk]
   [tokenscript.colors :as colors]
   [tokenscript.errors :as err]
   [tokenscript.functions :as functions]
   [tokenscript.registry :as reg]
   [tokenscript.symbols :as sym]
   [tokenscript.token-types :as token-types]
   [tokenscript.units :as units]
   [tokenscript.util :as u]))

(def default-language-options
  {:max-iterations 1000})

(defrecord Config [language-options colors units functions tokens inline-constants])

(defn make-config
  "Creates a config with the default color (hex) and unit registries."
  []
  (->Config default-language-options
            (colors/default-registry)
            (units/default-registry)
            (functions/empty-registry)
            (token-types/empty-registry)
            {}))

(defn register-schema
  "Registers one schema (`{:uri .. :schema ..}`) by its `:type`:
  `color`, `function`, `token` or `constants`. Unknown types are ignored.
  Schema formats: docs/schemas.md."
  [config {:keys [uri schema]}]
  (let [schema (walk/keywordize-keys schema)]
    (case (:type schema)
      "color" (update config :colors reg/register uri schema)
      "function" (update config :functions reg/register uri schema)
      "token" (update config :tokens reg/register uri schema)
      "unit" (update config :units reg/register uri schema)
      "constants" (if (:inline schema)
                    (update config :inline-constants
                            into
                            (map (fn [[k v]] [(if (keyword? k) (name k) (str k)) v]))
                            (:values schema))
                    config)
      config)))

(defn register-schemas
  [config schemas]
  (reduce register-schema config schemas))

(defn- check-conversion
  "Raises unless `unit` is its own `target` or the unit registry can
  convert the one to the other."
  [config token-type unit target]
  (let [registry   (:units config)
        source-uri (units/uri-by-keyword registry unit)
        target-uri (units/uri-by-keyword registry target)]
    (when-not (or (u/name= unit target)
                  (and source-uri target-uri (some? (reg/conversion-steps registry source-uri target-uri))))
      (err/raise :config/invalid-specification
                 {:data {:kind "token-units" :token-type token-type :unit unit :target target
                         :reason (if (and source-uri target-uri) :no-conversion :unknown-unit)}}))))

(defn accept-units
  "Sets the units the values of each token type may have, and the unit
  each of them converts to:

    {\"dimension\" {\"px\" \"px\" \"rem\" \"px\"}}

  A dimension in `em` then fails validation with `INVALID_UNIT`, and
  `tokenscript.core/convert-number` takes `1rem` to its target, `16px`.
  A plain number is up to the type. A unit kept as it is (`{\"em\" \"em\"}`)
  needs no unit schema; for another target, a unit the unit registry
  doesn't know or can't convert raises `:config/invalid-specification`."
  [config units-by-type]
  (reduce-kv (fn [config token-type units]
               (doseq [[unit target] units]
                 (check-conversion config token-type unit target))
               (update config :tokens token-types/register-units token-type units))
             config
             units-by-type))

(def valid-type-names
  "Type names accepted in variable declarations, in the order used by
  error messages."
  ["number" "string" "boolean" "numberwithunit" "color" "null" "list" "dictionary" "token"])

(defn empty-of-type
  "Empty (null) value of the declared type `base-type.sub-type`, e.g.
  `Color.RGB` -> a null RGB color. Nil when the type is not defined."
  [config base-type sub-type]
  ;; One key for both checks: declarations run in every schema script
  (let [base (u/name-key base-type)]
    (cond
      (= base "color") (cond
                         (nil? sub-type) (sym/color nil)
                         (reg/spec-by-name (:colors config) sub-type) (sym/color nil sub-type))
      (some? sub-type) nil
      :else (sym/empty-of-type base))))

(defn max-iterations
  [config]
  (get-in config [:language-options :max-iterations] (:max-iterations default-language-options)))
