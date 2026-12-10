;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns tokenscript.lexer-test
  (:require
   [clojure.string :as str]
   [clojure.test :as t]
   [tokenscript.lexer :as lex]
   [tokenscript.test-helpers :as h]))

(defn- types-and-values
  ([text] (types-and-values text nil))
  ([text opts]
   (mapv (juxt :type :value) (butlast (lex/tokenize text opts)))))

(t/deftest numbers-test
  (t/is (= [[:number "123"]] (types-and-values "123")))
  (t/is (= [[:number "123.45"]] (types-and-values "123.45")))
  (t/is (= [[:number "0.5"]] (types-and-values ".5")) "leading dot gets a zero")
  (t/is (= [[:number "1"] [:dot "."] [:string "to_string"] [:lparen "("] [:rparen ")"]]
           (types-and-values "1.to_string()"))
        "a dot not followed by a digit is a method call")
  (t/is (= :lexer/multiple-decimal-points (h/error-code #(lex/tokenize "3.3.3")))))

(t/deftest positions-test
  (let [[n r] (lex/tokenize "12 {hello}")]
    (t/is (= {:type :number :value "12" :line 1 :pos 0 :end-pos 2} n))
    (t/is (= [1 4 9] [(:line r) (:pos r) (:end-pos r)]) "reference positions exclude the braces")))

(t/deftest references-test
  (t/is (= [[:reference "hello"]] (types-and-values "{hello}")))
  (t/is (= [[:reference "myVar"]] (types-and-values "{  myVar  }")) "whitespace inside is dropped")
  (t/is (= [[:reference "a.b"] [:format "rem"]] (types-and-values "{a.b}rem")))
  (t/is (= :lexer/unterminated-reference (h/error-code #(lex/tokenize "{abc"))))
  (t/is (= :lexer/unterminated-reference (h/error-code #(lex/tokenize "{a{b}"))))
  (t/is (= :lexer/empty-variable-name (h/error-code #(lex/tokenize "{}")))))

(t/deftest formats-test
  (t/testing "unit keywords are formats only right after a number, reference or closing paren"
    (t/is (= [[:number "10"] [:format "px"]] (types-and-values "10px")))
    (t/is (= [[:number "3"] [:format "s"]] (types-and-values "3s")))
    (t/is (= [[:lparen "("] [:number "1"] [:rparen ")"] [:format "rem"]] (types-and-values "(1)rem")))
    (t/is (= [[:number "10"] [:string "px"]] (types-and-values "10 px")))
    (t/is (= [[:string "s"]] (types-and-values "s")))
    (t/is (= [[:number "50"] [:format "%"]] (types-and-values "50%")))
    (t/is (= [[:number "10"] [:format "PX"]] (mapv (juxt :type #(str/upper-case (:value %)))
                                                   (butlast (lex/tokenize "10PX"))))
          "formats are case insensitive"))
  (t/testing "a unit ends before a `-` that an operand follows"
    (t/is (= [[:number "5"] [:format "px"] [:operation "-"] [:number "3"]] (types-and-values "5px-3")))
    (t/is (= [[:number "5"] [:format "px"] [:operation "-"] [:number "3"]]
             (types-and-values "5px-3" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:format "rem"] [:operation "-"] [:reference "n"]] (types-and-values "5REM-{n}")))
    (t/is (= [[:reference "a"] [:format "px"] [:operation "-"] [:number "2"] [:format "px"]]
             (types-and-values "{a}px-2px")))
    (t/is (= [[:lparen "("] [:number "1"] [:rparen ")"] [:format "px"] [:operation "-"] [:number "1"]]
             (types-and-values "(1)px-1")))
    (t/is (= [[:number "5"] [:format "px"] [:operation "-"] [:lparen "("] [:number "2"] [:rparen ")"]]
             (types-and-values "5px-(2)")))
    (t/is (= [[:number "5"] [:format "px"] [:operation "-"] [:number "0.5"]] (types-and-values "5px-.5")))
    (t/is (= [[:number "5"] [:format "px"] [:operation "-"] [:operation "-"] [:number "3"]]
             (types-and-values "5px--3")))
    (t/is (= [[:number "5"] [:format "px"] [:operation "-"] [:string "abs"] [:lparen "("] [:number "3"] [:rparen ")"]]
             (types-and-values "5px-abs(3)")))
    (t/is (= [[:number "5"] [:format "px"] [:operation "-"] [:string "abs"] [:lparen "("] [:number "3"] [:rparen ")"]]
             (types-and-values "5px-abs(3)" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:format "px"] [:operation "-"] [:string "my-fn"] [:lparen "("] [:rparen ")"]]
             (types-and-values "5px-my-fn()")))
    (t/is (= [[:number "5"] [:format "px"] [:operation "-"] [:number "3"]] (types-and-values "5px- 3"))
          "whitespace after the `-` is skipped, as after the other operators")
    (t/is (= [[:number "5"] [:format "px"] [:operation "-"] [:reference "n"]] (types-and-values "5px-  {n}"))))
  (t/testing "a unit keeps a `-` that no operand follows"
    (t/is (= [[:number "5"] [:string "px-solid"]] (types-and-values "5px-solid")))
    (t/is (= [[:number "5"] [:string "px-solid"]] (types-and-values "5px-solid" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:string "px-px"]] (types-and-values "5px-px")))
    (t/is (= [[:number "5"] [:string "px-abs"]] (types-and-values "5px-abs")))
    (t/is (= [[:number "5"] [:string "px-abs"] [:lparen "("]] (take 3 (types-and-values "5px-abs (3)"))))
    (t/is (= [[:number "5"] [:string "px--solid"]] (types-and-values "5px--solid")))
    (t/is (= [[:number "5"] [:string "px-"]] (types-and-values "5px-")))
    (t/is (= [[:number "5"] [:string "px-"]] (types-and-values "5px- ")))
    (t/is (= [[:number "5"] [:string "px-"] [:string "solid"]] (types-and-values "5px- solid"))
          "a bare word after whitespace is no operand either"))
  (t/testing "greedy strings: the other math operators without an operand stay in the word too"
    (doseq [op ["+" "-" "*" "/" "^"]]
      (t/is (= [[:number "5"] [:string (str "px" op "solid")]]
               (types-and-values (str "5px" op "solid") {:greedy-strings? true})))
      (t/is (= [[:number "5"] [:string (str "px" op)]]
               (types-and-values (str "5px" op) {:greedy-strings? true})))
      (t/is (= [[:number "5"] [:format "px"] [:operation op] [:number "3"]]
               (types-and-values (str "5px" op "3") {:greedy-strings? true})))
      (t/is (= [[:number "5"] [:string (str "px" op)] [:string "solid"]]
               (types-and-values (str "5px" op " solid") {:greedy-strings? true})))
      (t/is (= [[:number "5"] [:format "px"] [:operation op] [:string "solid"]]
               (types-and-values (str "5px " op " solid") {:greedy-strings? true}))
            "an operator between spaces is an operator"))
    (t/is (= [[:number "5"] [:string "px+solid.x*2"]] (types-and-values "5px+solid.x*2" {:greedy-strings? true})))
    (t/is (= [[:reference "a"] [:string "px+solid"]] (types-and-values "{a}px+solid" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:format "px"]] (types-and-values "5px//solid" {:greedy-strings? true}))
          "`//` is still a comment"))
  (t/testing "greedy strings: an operator without an operand is a word after a number, a reference, `)` and `%` too"
    (t/is (= [[:number "5"] [:string "+solid"]] (types-and-values "5+solid" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:string "-solid"]] (types-and-values "5-solid" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:string "+"]] (types-and-values "5+" {:greedy-strings? true})))
    (t/is (= [[:reference "a"] [:string "-solid"]] (types-and-values "{a}-solid" {:greedy-strings? true})))
    (t/is (= [[:rparen ")"] [:string "/solid"]] (drop 2 (types-and-values "(1)/solid" {:greedy-strings? true}))))
    (t/is (= [[:number "5"] [:string "%+solid"]] (types-and-values "5%+solid" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:string "%-solid"]] (types-and-values "5%-solid" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:format "%"] [:operation "-"] [:number "3"]] (types-and-values "5%-3" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:operation "-"] [:number "3"]] (types-and-values "5-3" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:operation "+"] [:string "solid"]] (types-and-values "5 + solid" {:greedy-strings? true}))))
  (t/testing "greedy strings: a word that is no unit keeps an operator after it"
    (t/is (= [[:number "5"] [:string "unknown+solid"]] (types-and-values "5unknown+solid" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:string "unknown+3"]] (types-and-values "5unknown+3" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:string "unknown"]] (types-and-values "5unknown" {:greedy-strings? true}))))
  (t/testing "greedy strings: comparisons without an operand stay in the word, and take literals"
    (doseq [op ["==" "!=" ">" "<" ">=" "<=" "&&" "||"]]
      (t/is (= [[:number "5"] [:string (str "px" op "solid")]]
               (types-and-values (str "5px" op "solid") {:greedy-strings? true}))))
    (t/is (= [[:number "5"] [:format "px"] [:is-eq "=="] [:number "5"] [:format "px"]]
             (types-and-values "5px==5px" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:format "px"] [:is-eq "=="] [:reserved-keyword "null"]]
             (types-and-values "5px==null" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:format "px"] [:is-eq "=="] [:explicit-string "a"]]
             (types-and-values "5px==\"a\"" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:string "px+"] [:explicit-string "a"]]
             (types-and-values "5px+\"a\"" {:greedy-strings? true}))
          "math takes numbers only"))
  (t/testing "greedy strings: an operator with whitespace on one side only"
    (let [tokens (lex/tokenize "10px -5px" {:greedy-strings? true})]
      (t/is (= [[:number "10"] [:format "px"] [:operation "-"] [:number "5"] [:format "px"]]
               (mapv (juxt :type :value) (butlast tokens))))
      (t/is (= [nil nil true nil nil] (mapv :sign? (butlast tokens)))
            "after a space a `-` is the sign of the next value"))
    (t/is (= [nil nil nil nil] (mapv :sign? (butlast (lex/tokenize "10px - 5" {:greedy-strings? true})))))
    (t/is (= [nil nil nil nil] (mapv :sign? (butlast (lex/tokenize "10px-5" {:greedy-strings? true})))))
    (t/is (= [nil nil nil true nil] (mapv :sign? (butlast (lex/tokenize "5px--3" {:greedy-strings? true})))))
    (t/is (= [nil nil nil nil nil] (mapv :sign? (butlast (lex/tokenize "10px -5px")))) "a script has no signs")
    (t/is (= [[:number "5"] [:string "px-"] [:number "3"]] (types-and-values "5px- 3" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:string "+"] [:number "3"]] (types-and-values "5+ 3" {:greedy-strings? true})))
    (t/is (= [[:number "2"] [:string "*3"]] (types-and-values "2 *3" {:greedy-strings? true})))
    (t/is (= [[:number "5"] [:format "px"] [:string "-solid"]] (types-and-values "5px -solid" {:greedy-strings? true}))))
  (t/testing "greedy strings: inside parentheses and brackets the spaces around an operator don't count"
    (let [tokens (lex/tokenize "(10px -5px) [2 *3] min(5px+ 3) 10px -5px" {:greedy-strings? true})]
      (t/is (= [[:lparen "("] [:number "10"] [:format "px"] [:operation "-"] [:number "5"] [:format "px"] [:rparen ")"]
                [:lblock "["] [:number "2"] [:operation "*"] [:number "3"] [:rblock "]"]
                [:string "min"] [:lparen "("] [:number "5"] [:format "px"] [:operation "+"] [:number "3"] [:rparen ")"]
                [:number "10"] [:format "px"] [:operation "-"] [:number "5"] [:format "px"]]
               (mapv (juxt :type :value) (butlast tokens))))
      (t/is (= [21] (keep-indexed #(when (:sign? %2) %1) tokens))
            "only the `-` after the groups is a sign"))
    (t/is (= [[:lparen "("] [:number "1"] [:is-gt ">"] [:number "2"] [:rparen ")"]]
             (types-and-values "(1 >2)" {:greedy-strings? true})))
    (t/is (= [[:rparen ")"] [:rparen ")"] [:number "2"] [:string "*3"]]
             (types-and-values "))2 *3" {:greedy-strings? true}))
          "a stray closing bracket opens no group"))
  (t/testing "greedy strings: a sign or operator right before a word starts the word"
    (t/is (= [[:string "-apple-system"]] (types-and-values "-apple-system" {:greedy-strings? true})))
    (t/is (= [[:string "--my-var"]] (types-and-values "--my-var" {:greedy-strings? true})))
    (t/is (= [[:string "Arial"] [:comma ","] [:string "-apple-system"]]
             (types-and-values "Arial, -apple-system" {:greedy-strings? true})))
    (t/is (= [[:operation "-"] [:number "5"] [:format "px"]] (types-and-values "-5px" {:greedy-strings? true})))
    (t/is (= [[:operation "-"] [:reference "n"]] (types-and-values "-{n}" {:greedy-strings? true})))
    (t/is (= [[:operation "-"] [:string "abs"] [:lparen "("]] (take 3 (types-and-values "-abs(3)" {:greedy-strings? true}))))
    (t/is (= [[:operation "-"] [:string "apple-system"]] (types-and-values "-apple-system"))
          "not without greedy strings"))
  (t/testing "without greedy strings the other operators always end the number or unit"
    (t/is (= [[:number "5"] [:operation "+"] [:string "x"]] (types-and-values "5+x")))
    (t/is (= [[:number "5"] [:format "%"] [:operation "-"] [:string "x"]] (types-and-values "5%-x")))
    (t/is (= [[:number "5"] [:format "px"] [:is-eq "=="] [:string "x"]] (types-and-values "5px==x")))
    (doseq [op ["+" "*" "/" "^"]]
      (t/is (= [[:number "5"] [:format "px"] [:operation op] [:string "x"]]
               (types-and-values (str "5px" op "x"))))))
  (t/testing "a word that does not start with a unit keeps its `-`"
    (t/is (= [[:number "5"] [:string "pxx-3"]] (types-and-values "5pxx-3")))
    (t/is (= [[:number "5"] [:string "unknown-x"]] (types-and-values "5unknown-x")))
    (t/is (= [[:string "px-3"]] (types-and-values "px-3")))
    (t/is (= [[:number "5"] [:string "px-3"]] (types-and-values "5 px-3")))))

(t/deftest words-test
  (t/is (= [[:string "myVariable"]] (types-and-values "myVariable")))
  (t/is (= [[:string "my-variable_name"]] (types-and-values "my-variable_name")))
  (t/is (= [[:reserved-keyword "variable"]] (types-and-values "variable")))
  (t/is (= [[:reserved-keyword "true"]] (types-and-values "TRUE")) "keywords are case insensitive")
  (t/is (= [[:string "😀"]] (types-and-values "😀")) "emoji are identifiers"))

(t/deftest greedy-strings-test
  (t/testing "inline mode keeps urls and dotted paths together"
    (t/is (= [[:string "http://foo.bar"]] (types-and-values "http://foo.bar" {:greedy-strings? true})))
    (t/is (= [[:string "http"] [:colon ":"]] (types-and-values "http://foo.bar"))
          "in script mode `//` starts a comment")
    (t/is (= [[:string "foo"] [:dot "."] [:string "bar"]] (types-and-values "foo.bar"))))
  (t/testing "units are still extracted after numbers"
    (t/is (= [[:number "10"] [:format "rem"] [:operation "^"] [:number "2"]]
             (types-and-values "10rem^2" {:greedy-strings? true})))))

(t/deftest strings-test
  (t/is (= [[:explicit-string "hello world"]] (types-and-values "\"hello world\"")))
  (t/is (= [[:explicit-string "test"]] (types-and-values "'test'")))
  (t/is (= [[:template-string "a {b} ${c}"]] (types-and-values "`a {b} ${c}`")))
  (t/is (= [[:template-string "\\{x"]] (types-and-values "`\\{x`")) "escapes are preserved raw")
  (t/is (= :lexer/unterminated-string (h/error-code #(lex/tokenize "\"abc"))))
  (t/is (= :lexer/unterminated-template-string (h/error-code #(lex/tokenize "`abc")))))

(t/deftest hex-colors-test
  (t/is (= [[:hex-color "#FF00AA"]] (types-and-values "#FF00AA")))
  (t/is (= [[:hex-color "#F0A"]] (types-and-values "#F0A")))
  (t/is (= [[:hex-color "#F0A8"]] (types-and-values "#F0A8")))
  (t/is (= [[:hex-color "#FF00AA80"]] (types-and-values "#FF00AA80")))
  (t/is (= :lexer/invalid-hex-color-format (h/error-code #(lex/tokenize "#FF00A")))))

(t/deftest operators-test
  (t/is (= [[:string "a"] [:is-eq "=="] [:string "b"]] (types-and-values "a == b")))
  (t/is (= [[:string "a"] [:assign "="] [:number "1"]] (types-and-values "a = 1")))
  (t/is (= [[:is-not-eq "!="] [:is-gt-eq ">="] [:is-lt-eq "<="] [:is-gt ">"] [:is-lt "<"]]
           (types-and-values "!= >= <= > <")))
  (t/is (= [[:logic-and "&&"] [:logic-or "||"] [:operation "!"]] (types-and-values "&& || !")))
  (t/is (= [[:operation "+"] [:operation "-"] [:operation "*"] [:operation "/"] [:operation "^"]]
           (types-and-values "+ - * / ^")))
  (t/is (= [[:lblock "["] [:rblock "]"] [:comma ","] [:semicolon ";"] [:colon ":"]]
           (types-and-values "[ ] , ; :"))))

(t/deftest comments-and-lines-test
  (t/is (= [[:number "1"] [:number "2"]] (types-and-values "1 // comment\n2")))
  (t/is (= 2 (:line (second (lex/tokenize "1\n2"))))))

(t/deftest invalid-character-test
  (t/is (= :lexer/invalid-character (h/error-code #(lex/tokenize "1 ´ 2")))))

(t/deftest tolerant-mode-test
  (t/is (= [[:partial-reference "ab"]] (types-and-values "{ab" {:tolerant? true})))
  (t/is (= [[:partial-string "ab"]] (types-and-values "\"ab" {:tolerant? true})))
  (t/is (= [[:hex-color "#FF"]] (types-and-values "#FF" {:tolerant? true})))
  (t/is (= [[:number "1"] [:number "2"]] (types-and-values "1 ´ 2" {:tolerant? true}))
        "invalid characters are skipped"))
