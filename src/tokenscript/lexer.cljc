;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns tokenscript.lexer
  "Tokenizer for tokenscript source text. Bare words, greedy strings and
  unit adjacency are described in
  docs/language.md.

  The lexer is a pure function over a `LexerState` record, so the
  parser can peek ahead without side effects:

    (let [[token state'] (next-token (make-lexer \"1 + 2\"))] ...)

  Tokens are maps `{:type :number :value \"1\" :line 1 :pos 0 :end-pos 1}`.
  Positions are UTF-16 code unit offsets into the source, matching the
  other tokenscript implementations."
  (:require
   [tokenscript.errors :as err]
   [tokenscript.util :as u]))

;; Vocabulary -----------------------------------------------------------------

(def supported-formats
  "Unit keywords (`SupportedFormats` in the TS implementation)."
  ["px" "em" "rem" "vw" "vh" "pt" "in" "cm" "mm" "deg" "turn" "rad" "grad" "%" "s" "ms" "ch"])

(def supported-format-set (set supported-formats))

(def reserved-keywords
  #{"true" "false" "null" "undefined" "while" "if" "else" "elif" "return" "variable" "for"})

(def script-only-statement-keywords
  "Keywords that introduce statements, valid in script mode only."
  #{"variable" "if" "while" "for" "return"})

(def uninterpreted-keywords
  ["inside" "outside" "above" "below" "left" "right" "top" "bottom" "before"
   "after" "between" "uppercase" "lowercase" "underline" "none" "innerShadow"
   "outerShadow" "shadow"])

(def uninterpreted-keyword-set (set uninterpreted-keywords))

(def token-type-names
  "Cross runtime names of the token types, used in error messages."
  {:reference "REFERENCE" :number "NUMBER" :operation "OPERATION" :format "FORMAT"
   :lparen "LPAREN" :rparen "RPAREN" :eof "EOF" :comma "COMMA" :hex-color "HEX_COLOR"
   :string "STRING" :explicit-string "EXPLICIT_STRING" :template-string "TEMPLATE_STRING"
   :assign "ASSIGN" :is-eq "IS_EQ" :is-gt "GT" :is-lt "LT" :is-gt-eq "IS_GT_EQ"
   :is-lt-eq "IS_LT_EQ" :is-not-eq "IS_NOT_EQ" :reserved-keyword "RESERVED_KEYWORD"
   :semicolon "SEMICOLON" :logic-not "LOGIC_NOT" :colon "COLON" :dot "DOT"
   :logic-and "LOGIC_AND" :logic-or "LOGIC_OR" :lblock "LBLOCK" :rblock "RBLOCK"
   :partial-reference "PARTIAL_REFERENCE" :partial-string "PARTIAL_STRING"})

(defn token-type-name
  [type]
  (get token-type-names type (str type)))

;; State ----------------------------------------------------------------------

;; A record rather than a map: the lexer reads and updates the state for
;; every token. `depth` counts the open parentheses and brackets.
(defrecord LexerState [text pos line column last-unitable tolerant? greedy-strings? depth])

(defn make-lexer
  "Creates the lexer state for `text`. Options:

    :tolerant?       return partial tokens instead of raising on
                     incomplete input
    :greedy-strings? unquoted strings consume everything up to whitespace
                     or a structural delimiter (inline mode)"
  ([text] (make-lexer text nil))
  ([text {:keys [tolerant? greedy-strings?]}]
   (->LexerState (or text "") 0 1 1 nil (boolean tolerant?) (boolean greedy-strings?) 0)))

(defn- char-of
  "One char string at `i` of `text`, nil out of range."
  [^String text i]
  (when (< -1 i (count text))
    (subs text i (inc i))))

(defn- ch=
  "Equality of two one char strings (or nil). JavaScript compares strings
  by value with `identical?`, which skips the protocol dispatch of `=`."
  [a b]
  #?(:clj (= a b)
     :cljs (identical? a b)))

(defn- char-at
  [st i]
  (char-of (:text st) i))

(defn- current
  [st]
  (char-at st (:pos st)))

(defn- peek-char
  ([st] (peek-char st 1))
  ([st n] (char-at st (+ (:pos st) n))))

;; Readers scan ahead by index and move the state once per token with
;; `advance-to`, instead of building a new state for every char.

(defn- advance-to
  "State moved to position `end`, counting lines and columns."
  [st end]
  (let [text (:text st)]
    (loop [i (:pos st) line (:line st) column (:column st)]
      (if (< i end)
        (if (ch= "\n" (char-of text i))
          (recur (inc i) (inc line) 1)
          (recur (inc i) line (inc column)))
        ;; One new record instead of three with a variadic assoc
        (->LexerState text end line column (:last-unitable st) (:tolerant? st) (:greedy-strings? st)
                      (:depth st))))))

(defn- advance
  [st]
  (advance-to st (inc (:pos st))))

(defn- lex-error
  [st code data]
  (err/raise code {:line (:line st) :data data}))

(defn- eat
  [st c]
  (if (= (current st) c)
    (advance st)
    (lex-error st :lexer/expected-character {:expected c :got (current st)})))

(defn- skip-whitespace
  [st]
  (let [text (:text st)
        start (:pos st)
        end (loop [i start] (if (u/space? (char-of text i)) (recur (inc i)) i))]
    (if (= end start) st (advance-to st end))))

(defn- skip-line
  [st]
  (let [st (loop [st st]
             (let [c (current st)]
               (if (and (some? c) (not= c "\n")) (recur (advance st)) st)))]
    (if (= (current st) "\n") (eat st "\n") st)))

(defn- token
  [type value st start-pos]
  {:type type :value value :line (:line st) :pos start-pos :end-pos (:pos st)})

(defn- digit-start-at?
  "Python like isdigit that also accepts numbers starting with `.`."
  [text i]
  (let [c (char-of text i)]
    (and (some? c)
         (or (u/digit? c)
             (and (ch= c ".") (u/digit? (char-of text (inc i))))))))

(defn- valid-identifier-start?
  [c]
  (when (some? c)
    (or (u/alpha? c)
        (let [cp (u/code-point c)]
          (and (> cp 127)
               (not= cp 180)  ; forward tick
               (not= cp 96)))))) ; backtick

(defn- valid-string-element?
  [c]
  (when (some? c)
    (let [cp (u/code-point c)]
      (or (u/alphanumeric? c) (= cp 45) (= cp 95) (> cp 127)))))

(def ^:private greedy-delimiters
  #{"{" "}" "(" ")" "[" "]" "," "\"" "'" ";"})

(defn- valid-string-element-greedy?
  [c]
  (and (some? c)
       (not (u/space? c))
       (not (contains? greedy-delimiters c))))

(defn- valid-format-position?
  [{:keys [last-unitable]} start-pos]
  (and (some? last-unitable) (= (:end-pos last-unitable) start-pos)))

;; Token readers --------------------------------------------------------------

(defn- read-number
  [st]
  (let [text (:text st)
        start (:pos st)
        initial (if (= (char-of text start) ".") "0" "")
        ;; Every consumed char is part of the number
        text-of (fn [end] (str initial (subs text start end)))
        finish (fn [end]
                 (let [st (advance-to st end)
                       tok (token :number (text-of end) st start)]
                   [tok (assoc st :last-unitable tok)]))]
    (loop [i start has-point? false]
      (let [c (char-of text i)]
        (cond
          (and (some? c) (u/digit? c))
          (recur (inc i) has-point?)

          (= c ".")
          (cond
            ;; A dot not followed by a digit is a method call dot (1.to_string())
            (not (u/digit? (char-of text (inc i))))
            (finish i)

            has-point?
            (lex-error (advance-to st i) :lexer/multiple-decimal-points {:value (str (text-of i) c)})

            :else
            (recur (inc i) true))

          :else
          (finish i))))))

(defn- classify-word
  "Returns the keyword/format/string token for an identifier-like word."
  [st result start simple?]
  (let [normalized (u/name-key result)]
    (cond
      (and simple? (contains? reserved-keywords normalized))
      (token :reserved-keyword normalized st start)

      (and simple? (contains? supported-format-set normalized) (valid-format-position? st start))
      (token :format normalized st start)

      :else
      (token :string result st start))))

(defn- word-end
  "End of the run of word chars that starts at `i`."
  [text i]
  (if (valid-string-element? (char-of text i))
    (recur text (inc i))
    i))

(defn- greedy-word-end
  "End of the run of greedy word chars that starts at `i`."
  [text i]
  (if (valid-string-element-greedy? (char-of text i))
    (recur text (inc i))
    i))

(defn- space-end
  "End of the whitespace that starts at `i`."
  [text i]
  (if (u/space? (char-of text i))
    (recur text (inc i))
    i))

(def ^:private literal-keywords
  #{"true" "false" "null" "undefined"})

(def ^:private literal-starts
  "First chars of a reference, a parenthesis, a quoted string, a hex color
  and a list."
  #{"{" "(" "\"" "'" "`" "#" "["})

(defn- operator-end
  "End of the binary operator that starts at `i`, nil when none does.
  `//` is a comment."
  [text i]
  (let [p (char-of text (inc i))]
    (case (char-of text i)
      ("+" "-" "*" "^") (inc i)
      "/" (when-not (ch= p "/") (inc i))
      ("=" "!") (when (ch= p "=") (+ i 2))
      (">" "<") (if (ch= p "=") (+ i 2) (inc i))
      "&" (when (ch= p "&") (+ i 2))
      "|" (when (ch= p "|") (+ i 2))
      nil)))

(def ^:private math-operator-chars
  #{"+" "-" "*" "/" "^"})

(defn- operand-at?
  "True when an operand starts at `i`: a number, a reference, a
  parenthesis or a function call (a name with `(` right after it), with
  any signs before it (`5px--3`). With `literals?` a quoted string, a
  hex color, a list, `true`, `false` and `null` as well. A bare word is
  none. With `spaces?` the operand may follow whitespace (`5px- 3`)."
  [text i literals? spaces?]
  (let [c (char-of text i)]
    (cond
      (nil? c) false
      (u/space? c) (and spaces? (recur text (space-end text i) literals? spaces?))
      (or (ch= c "-") (ch= c "+")) (recur text (inc i) literals? spaces?)
      (valid-identifier-start? c) (let [end (word-end text i)]
                                    (or (ch= "(" (char-of text end))
                                        (and literals?
                                             (contains? literal-keywords (u/name-key (subs text i end))))))
      :else (or (digit-start-at? text i)
                (ch= c "{")
                (ch= c "(")
                (and literals? (contains? literal-starts c))))))

(defn- operand-after?
  "True when the operator from `i` to `end` has an operand. Math takes
  numbers only, so a literal that is none is no operand of it."
  [text i end spaces?]
  (operand-at? text end (not (contains? math-operator-chars (char-of text i))) spaces?))

(defn- dangling-operator-at?
  "True when an operator without an operand right after it starts at `i`."
  [text i]
  (let [end (operator-end text i)]
    (and (some? end) (not (operand-after? text i end false)))))

(def ^:private prefix-chars
  "Chars after which a value starts: brackets, separators and operators."
  #{"(" "[" "," ":" ";" "+" "-" "*" "/" "^" "=" "<" ">" "!" "&" "|"})

(defn- value-before?
  "True when a value ends right before `i`."
  [text i]
  (let [c (char-of text (dec i))]
    (and (some? c) (not (u/space? c)) (not (contains? prefix-chars c)))))

(defn- spaced-operators?
  "True where an operator reads by the spaces around it: in a token value,
  outside parentheses and brackets. StyleDictionary never splits a group
  into values, so `(2 *3)` is math."
  [st]
  (and (:greedy-strings? st) (zero? (:depth st))))

(defn- operator-role
  "How the operator at `i` of a token value reads, nil when none starts
  there; asked only outside groups (`spaced-operators?`). It is an
  `:operator` with operands right before and after it (`5px-3`) or
  between spaces (`5px - 3`). With whitespace on one side only it is
  none: after a space a `+` or `-` is the `:sign` of the value it starts
  (`10px -5px` is two values), and anything else is part of a bare
  `:word` (`5px- 3`, `-apple-system`, `2 *3`)."
  [text i]
  (when-let [end (operator-end text i)]
    (let [c (char-of text i)
          after (char-of text end)]
      (cond
        (value-before? text i) (if (operand-after? text i end false) :operator :word)
        (or (nil? after) (u/space? after)) :operator
        (and (or (ch= c "-") (ch= c "+")) (operand-at? text end false false)) :sign
        :else :word))))

(defn- unit-end
  "End of a word in a format position, whose word chars run from `start`
  to `end`. A unit with an operator right after it ends before the
  operator when an operand follows: `5px-3` is `5px - 3` and not 5 and
  the word `px-3`. An operator without an operand belongs to a bare
  word, as far as the mode's words go: `5px-solid` is 5 and the word
  `px-solid`, and with greedy strings `5px+solid` is 5 and `px+solid`.
  A word that is no unit is no operand, so with greedy strings an
  operator after it belongs to it: `5unknown+3` is 5 and `unknown+3`.
  Where operators don't read by spaces, a script and a group of a token
  value, the operand may follow whitespace: `(5px+ 3)` is `8px`."
  [{:keys [text greedy-strings?] :as st} start end]
  (let [cut (loop [i start]
              (if (or (= i end) (ch= (char-of text i) "-")) i (recur (inc i))))
        unit? (contains? supported-format-set (u/name-key (subs text start cut)))
        ;; Without greedy strings `-` is the only operator in a word
        operator (cond
                   (not unit?) (when greedy-strings? end)
                   (or greedy-strings? (< cut end)) cut)
        op-end (when operator (operator-end text operator))]
    (cond
      (nil? op-end) end
      ;; A script takes the operand after whitespace too, as it does
      ;; after its other operators, and so does a group
      (and unit? (operand-after? text operator op-end (not (spaced-operators? st)))) cut
      greedy-strings? (greedy-word-end text end)
      :else end)))

(defn- read-greedy-word
  "Reads a bare word up to whitespace or a delimiter."
  [st]
  (let [start (:pos st)
        end (greedy-word-end (:text st) start)
        st (advance-to st end)]
    [(token :string (subs (:text st) start end) st start) st]))

(defn- read-word
  "Reads an unquoted identifier/string element."
  [st]
  (let [start (:pos st)
        format-position? (valid-format-position? st start)
        greedy? (and (:greedy-strings? st) (not format-position?))
        check (if greedy? valid-string-element-greedy? valid-string-element?)]
    (loop [i start simple? true]
      (let [c (char-of (:text st) i)]
        (if (check c)
          (recur (inc i)
                 (and simple? (or (u/alphanumeric? c) (= c "-") (= c "_"))))
          (let [end (if format-position? (unit-end st start i) i)
                st (advance-to st end)]
            [(classify-word st (subs (:text st) start end) start (and simple? (<= end i))) st]))))))

(defn- read-reference
  [st]
  (let [st (eat st "{")
        text (:text st)
        ref-start (:pos st)
        ;; The name is the consumed text without whitespace
        text-of (fn [end spaces?]
                  (let [raw (subs text ref-start end)]
                    (if spaces?
                      (->> raw (map str) (remove u/space?) (apply str))
                      raw)))]
    (loop [i ref-start spaces? false]
      (let [c (char-of text i)]
        (cond
          (and (ch= c "{") (:tolerant? st))
          (let [st (advance-to st i)]
            [(token :partial-reference (text-of i spaces?) st ref-start) st])

          (ch= c "{")
          (lex-error (advance-to st i) :lexer/unterminated-reference {})

          (nil? c)
          (let [st (advance-to st i)]
            (if (:tolerant? st)
              [(token :partial-reference (text-of i spaces?) st ref-start) st]
              (lex-error st :lexer/unterminated-reference {})))

          (ch= c "}")
          (let [st (advance-to st i)
                result (text-of i spaces?)]
            (if (= result "")
              (if (:tolerant? st)
                [(token :partial-reference "" st ref-start) st]
                (lex-error st :lexer/empty-variable-name {}))
              (let [st' (eat st "}")
                    tok {:type :reference :value result :line (:line st')
                         :pos ref-start :end-pos i}]
                ;; Format adjacency uses the position after the closing brace
                [tok (assoc st' :last-unitable (assoc tok :end-pos (:pos st')))])))

          (u/space? c)
          (recur (inc i) true)

          :else
          (recur (inc i) spaces?))))))

(defn- read-explicit-string
  [st quote]
  (let [start (:pos st)
        st (eat st quote)]
    (loop [st st result ""]
      (let [c (current st)]
        (cond
          (nil? c)
          (if (:tolerant? st)
            [(token :partial-string result st start) st]
            (lex-error st :lexer/unterminated-string {:quote-type quote}))

          (= c quote)
          (let [st (eat st quote)]
            [(token :explicit-string result st start) st])

          :else
          (recur (advance st) (str result c)))))))

(defn- read-template-string
  [st]
  (let [start (:pos st)
        st (eat st "`")]
    (loop [st st result ""]
      (let [c (current st)]
        (cond
          (nil? c)
          (if (:tolerant? st)
            [(token :template-string result st start) st]
            (lex-error st :lexer/unterminated-template-string {}))

          (= c "`")
          (let [st (eat st "`")]
            [(token :template-string result st start) st])

          (and (= c "\\") (contains? #{"{" "$" "`" "\\"} (peek-char st)))
          (recur (-> st advance advance) (str result "\\" (peek-char st)))

          :else
          (recur (advance st) (str result c)))))))

(defn- read-hex-color
  [st]
  (let [text (:text st)
        start (:pos st)
        end (loop [i start]
              (let [c (char-of text i)]
                (if (and (some? c) (or (u/alpha? c) (digit-start-at? text i) (= c "#")))
                  (recur (inc i))
                  i)))
        result (subs text start end)
        st (advance-to st end)]
    (if (contains? #{4 5 7 9} (count result))
      [(token :hex-color result st start) st]
      (if (:tolerant? st)
        [(token :hex-color result st start) st]
        (lex-error st :lexer/invalid-hex-color-format
                   {:value result})))))

(defn- simple-token
  "Consumes `s` and returns a token of `type` with `value`."
  ([st type value s] (simple-token st type value s false))
  ([st type value s unitable?]
   ;; The caller has checked that the input starts with `s`
   (let [start (:pos st)
         st (advance-to st (+ start (count s)))
         tok (token type value st start)]
     [tok (if unitable? (assoc st :last-unitable tok) st)])))

(defn- nest
  "The `[token state]` of a bracket with the depth moved by `f`."
  [[tok st] f]
  [tok (assoc st :depth (max 0 (f (:depth st))))])

(defn next-token
  "Returns `[token state']`. Raises on invalid input unless the lexer is
  tolerant, in which case invalid characters are skipped and partial
  tokens are produced."
  [st]
  (let [st (skip-whitespace st)
        text (:text st)
        pos (:pos st)
        c (char-of text pos)
        p (char-of text (inc pos))
        spaced? (spaced-operators? st)
        role (when spaced? (operator-role text pos))]
    (cond
      (nil? c)
      [(token :eof nil st pos) st]

      (and (ch= c "/") (ch= p "/"))
      (recur (skip-line st))

      (digit-start-at? text pos) (read-number st)
      (or (ch= c "'") (ch= c "\"")) (read-explicit-string st c)
      (ch= c "`") (read-template-string st)
      (valid-identifier-start? c) (read-word st)
      (ch= c "{") (read-reference st)

      ;; A token value: an operator that has whitespace on one side only,
      ;; or no operand, is the sign of a value or part of a bare word
      (= role :word)
      (read-greedy-word st)

      (= role :sign)
      (let [[tok st] (simple-token st :operation c c)]
        [(assoc tok :sign? true) st])

      ;; and so is a `%` with such an operator right after it (`5%-solid`)
      (and spaced?
           (ch= c "%")
           (valid-format-position? st pos)
           (dangling-operator-at? text (inc pos)))
      (read-greedy-word st)

      :else
      (case c
        "[" (nest (simple-token st :lblock "[" "[") inc)
        "]" (nest (simple-token st :rblock "]" "]") dec)
        "!" (if (ch= p "=")
              (simple-token st :is-not-eq "!=" "!=")
              (simple-token st :operation "!" "!"))
        "+" (simple-token st :operation "+" "+")
        "-" (simple-token st :operation "-" "-")
        "*" (simple-token st :operation "*" "*")
        "/" (simple-token st :operation "/" "/")
        "^" (simple-token st :operation "^" "^")
        "(" (nest (simple-token st :lparen "(" "(") inc)
        ")" (nest (simple-token st :rparen ")" ")" true) dec)
        "," (simple-token st :comma "," ",")
        "." (simple-token st :dot "." ".")
        "#" (read-hex-color st)
        "%" (simple-token st :format "%" "%")
        "=" (if (ch= p "=")
              (simple-token st :is-eq "==" "==")
              (simple-token st :assign "=" "="))
        ">" (if (ch= p "=")
              (simple-token st :is-gt-eq ">=" ">=")
              (simple-token st :is-gt ">" ">"))
        "<" (if (ch= p "=")
              (simple-token st :is-lt-eq "<=" "<=")
              (simple-token st :is-lt "<" "<"))
        ";" (simple-token st :semicolon ";" ";")
        ":" (simple-token st :colon ":" ":")
        (cond
          (and (ch= c "&") (ch= p "&")) (simple-token st :logic-and "&&" "&&")
          (and (ch= c "|") (ch= p "|")) (simple-token st :logic-or "||" "||")
          (:tolerant? st) (recur (advance st))
          :else (lex-error st :lexer/invalid-character {:char c :position pos}))))))

(defn tokenize
  "Tokenizes the whole input, returning a vector of tokens including the
  final `:eof` token."
  ([text] (tokenize text nil))
  ([text opts]
   (loop [st (make-lexer text opts) acc (transient [])]
     (let [[tok st] (next-token st)
           acc (conj! acc tok)]
       (if (= :eof (:type tok))
         (persistent! acc)
         (recur st acc))))))

(defn source-info
  [{:keys [text pos line column]}]
  {:text text :pos pos :line line :column column})
