;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns tokenscript.language-test
  "The language end to end: literals and references, strings and
  implicit lists, math, control flow, the List and Dictionary methods,
  `type()` and null handling. A result is the printed value with its
  full type name, or the code of the raised error."
  (:require
   [clojure.test :as t]
   [tokenscript.errors :as err]
   [tokenscript.symbols :as sym]
   [tokenscript.test-helpers :as h]))

(defn- run
  [text references mode]
  (try
    (let [result (h/evaluate text references {:mode mode})]
      [(sym/->string-result result (h/core-config)) (sym/result-type-name result)])
    (catch #?(:clj Throwable :cljs :default) e
      (if (err/language-error? e)
        (:code (ex-data e))
        (throw e)))))

(defn- inline
  "Result of a token value expression."
  ([text] (inline text nil))
  ([text references] (run text references :inline)))

(defn- script
  "Result of a script."
  ([text] (script text nil))
  ([text references] (run text references :script)))

(t/deftest references-and-literals-test
  (t/is (= ["2" "Number"] (script "{🔝}" {"🔝" 2})))
  (t/is (= ["🌈" "String"] (inline "{tokenscript}" {"tokenscript" "🌈"})))
  (t/is (= ["1" "Number"] (script "variable 🍑: Number = 1; return 🍑;")))
  (t/is (= ["😍" "String"] (script "variable tokenscript: String = \"😍\"; return tokenscript;")))
  (t/is (= ["HELLO, WORLD" "List"] (inline "\"HELLO WORLD\".spLit(\" \")")))
  (t/is (= ["hello" "String"] (inline "\"HELLO\".loweR()")))
  (t/is (= ["#ff0000" "Color.Hex"] (script "variable c: Color = #ff0000; return c;")))
  (t/is (= ["175px" "NumberWithUnit.Px"] (inline "({hello}rem + 9rem) / 2 + 55px" {"hello" 6})))
  (t/is (= ["6rem" "NumberWithUnit.Rem"] (inline "{x} * {x} + {x}rem" {"x" 2})))
  (t/is (= ["2rem" "NumberWithUnit.Rem"] (inline "{x}rem" {"x" 2})))
  (t/is (= ["6rem" "NumberWithUnit.Rem"] (inline "{x} * {x} + {x}" {"x" (sym/number-with-unit 2 "rem")})))
  (t/is (= ["true" "Boolean"] (script "variable a: Boolean = true; return a;")))
  (t/is (= ["6" "Number"] (inline "{hello }" {"hello" 6})))
  (t/is (= :operations/cannot-compare-units (inline "12rem == 12px")))
  (t/is (= ["8rem" "NumberWithUnit.Rem"] (inline "{a} * ({a} + {a})rem" {"a" 2})))
  (t/is (= :lexer/invalid-character (inline "{a} * {a} + {a} ´ 2" {"a" 2})))
  (t/is (= ["10" "Number"] (script "variable n: Number = 0; while(n < 10) [ n = n+1; ] return n;"))))

(t/deftest strings-and-implicit-lists-test
  (t/is (= ["1unknown" "String"] (inline "\"1unknown\"")))
  (t/is (= ["3D Font" "String"] (inline "\"3D Font\"")))
  (t/is (= ["1 + 1" "String"] (inline "\"1 + 1\"")))
  (t/is (= ["10 20 30" "List.Implicit"] (inline "10 20 30")))
  (t/is (= ["10px 20px 30px 40px" "List.Implicit"] (inline "10px 20px 30px 40px")))
  (t/is (= ["3 D Font" "List.Implicit"] (inline "3D Font")))
  (t/is (= ["test123" "String"] (inline "test123")))
  (t/is (= ["2 unknown" "List.Implicit"] (inline "1 + 1 unknown")))
  (t/is (= ["9 foo" "List.Implicit"] (inline "(1 + 2) * 3foo")))
  (t/is (= ["1.5 unknown" "List.Implicit"] (inline "1.5unknown")))
  (t/is (= ["-1 unknown" "List.Implicit"] (inline "-1unknown")))
  (t/is (= ["5 test" "List.Implicit"] (inline "5test")))
  (t/is (= ["my_variable" "String"] (inline "my_variable")))
  (t/is (= ["hello world" "String"] (inline "\"HELLO\".lower().concat(\" WORLD\".lower())")))
  (t/is (= ["4" "Number"] (inline "\"hello\".length() - 1")))
  (t/is (= ["hello" "String"] (inline "\"HELLO\".lower()")))
  (t/is (= ["H, E, L, L, O" "List"] (inline "\"HELLO\".split()")))
  (t/is (= ["HELLO, WORLD" "List"] (inline "\"HELLO🔥WORLD\".split(\"🔥\")")))
  (t/is (= ["HELLO, WORLD" "List"] (inline "\"HELLO WORLD\".split(\" \")"))))

(t/deftest inline-math-test
  (t/is (= ["7" "Number"] (inline "4+{x}" {"x" 3})))
  (t/is (= ["2.333333333333333" "Number"] (inline "(1 + -3) * 2 + (4/3) + 5")))
  ;; JavaScript number formatting: 7, not 7.0
  (t/is (= ["7" "Number"] (inline "4 + 2.5 + 3 - 2.5")))
  (t/is (= ["9" "Number"] (inline "4 + 2 * 3 - 5 / 5")))
  (t/is (= ["6" "Number"] (inline "4 + -2 + 3 - -1")))
  (t/is (= ["1rem" "NumberWithUnit.Rem"] (inline "10rem * 10%")))
  ;; A `-` between a unit and an operand is a minus
  (t/is (= ["2px" "NumberWithUnit.Px"] (inline "5px-3")))
  (t/is (= ["3px" "NumberWithUnit.Px"] (inline "5px-2px")))
  (t/is (= ["3px" "NumberWithUnit.Px"] (inline "5px-{n}" {"n" 2})))
  (t/is (= ["3rem" "NumberWithUnit.Rem"] (inline "5rem-{n}" {"n" 2})))
  (t/is (= ["2px" "NumberWithUnit.Px"] (inline "{d}px-3" {"d" 5})))
  (t/is (= ["2px" "NumberWithUnit.Px"] (script "return 5px-3;")))
  (t/is (= ["-2px" "NumberWithUnit.Px"] (inline "3-5px")))
  (t/is (= ["0px" "NumberWithUnit.Px"] (inline "5px-3-2")))
  (t/is (= ["8px" "NumberWithUnit.Px"] (inline "5px--3")))
  (t/is (= ["4.5px" "NumberWithUnit.Px"] (inline "5px-.5")))
  (t/is (= ["3px" "NumberWithUnit.Px"] (inline "5px-(2)")))
  (t/is (= ["7px" "NumberWithUnit.Px"] (inline "5px-(-2)")))
  (t/is (= ["2px" "NumberWithUnit.Px"] (inline "5px-abs(3)")))
  (t/is (= ["2px" "NumberWithUnit.Px"] (inline "5px-ABS(-3)")))
  (t/is (= ["8px" "NumberWithUnit.Px"] (inline "5px--abs(3)")))
  (t/is (= ["3px" "NumberWithUnit.Px"] (inline "5px-max(1px, 2px)")))
  (t/is (= ["2px" "NumberWithUnit.Px"] (script "return 5px-abs(3);")))
  (t/is (= :interpreter/unknown-function (inline "5px-solid(3)")))
  ;; The operand reads like after the other operators
  (doseq [[operand minus plus] [["3" "2px" "8px"]
                                ["3px" "2px" "8px"]
                                [".5" "4.5px" "5.5px"]
                                ["-3" "8px" "2px"]
                                ["{n}" "3px" "7px"]
                                ["(2)" "3px" "7px"]
                                ["abs(3)" "2px" "8px"]]]
    (t/is (= [minus "NumberWithUnit.Px"] (inline (str "5px-" operand) {"n" 2})) operand)
    (t/is (= [plus "NumberWithUnit.Px"] (inline (str "5px+" operand) {"n" 2})) operand))
  (t/is (= ["1px" "NumberWithUnit.Px"] (inline "min(5px-3, 1px)")))
  (t/is (= ["8px 4px" "List.Implicit"] (inline "10px-2 5px-1")))
  (t/is (= ["-43px" "NumberWithUnit.Px"] (inline "5px-3rem")))
  (t/is (= :operations/cannot-mix-units (inline "5em-2px")))
  ;; Without an operand the `-` stays in the word
  (t/is (= ["5 px-solid" "List.Implicit"] (inline "5px-solid")))
  (t/is (= ["12 pt-bold" "List.Implicit"] (inline "12pt-bold")))
  (t/is (= ["0.3 s-ease" "List.Implicit"] (inline "0.3s-ease")))
  (t/is (= ["5 px-px" "List.Implicit"] (inline "5px-px")))
  (t/is (= ["5 px-abs" "List.Implicit"] (inline "5px-abs")))
  (t/is (= ["5 px--solid" "List.Implicit"] (inline "5px--solid")))
  (t/is (= ["5 px-" "List.Implicit"] (inline "5px-")))
  (t/is (= ["5 px-x" "List.Implicit"] (script "variable x: Number = 2; return 5px-x;")))
  ;; A token value: an operator without an operand is part of a word.
  ;; Between spaces it is math and the word a wrong operand
  (doseq [op ["+" "-" "*" "/" "^"]]
    (t/is (= [(str "5 px" op "solid") "List.Implicit"] (inline (str "5px" op "solid"))) op)
    (t/is (= [(str "5 px" op) "List.Implicit"] (inline (str "5px" op))) op)
    (t/is (= [(str "5 px" op "solid 2px") "List.Implicit"] (inline (str "5px" op "solid 2px"))) op)
    (t/is (= [(str "5 px" op " solid") "List.Implicit"] (inline (str "5px" op " solid"))) op)
    (t/is (= [(str "5 " op "solid") "List.Implicit"] (inline (str "5" op "solid"))) op)
    (t/is (= [(str "5 %" op "solid") "List.Implicit"] (inline (str "5%" op "solid"))) op)
    (t/is (= [(str "5 unknown" op "solid") "List.Implicit"] (inline (str "5unknown" op "solid"))) op)
    (t/is (= :interpreter/arithmetic-requires-number (inline (str "5 " op " solid"))) op)
    (t/is (= :interpreter/arithmetic-requires-number (inline (str "5% " op " solid"))) op)
    (t/is (= :interpreter/arithmetic-requires-number (inline (str "5px " op " solid"))) op))
  (t/is (= ["2 px+solid" "List.Implicit"] (inline "{n}px+solid" {"n" 2})))
  (t/is (= ["2 -solid" "List.Implicit"] (inline "{n}-solid" {"n" 2})))
  (t/is (= ["5 unknown+3" "List.Implicit"] (inline "5unknown+3")))
  (t/is (= ["5 px+ a" "List.Implicit"] (inline "5px+\"a\"")))
  (t/is (= ["12 px/normal Arial" "List.Implicit"] (inline "12px/normal Arial")))
  (t/is (= ["8px Arial" "List.Implicit"] (inline "12px/1.5 Arial")))
  ;; Comparisons too, which take literals as operands
  (t/is (= ["5 px==solid" "List.Implicit"] (inline "5px==solid")))
  (t/is (= ["5 px>solid" "List.Implicit"] (inline "5px>solid")))
  (t/is (= ["5 ==solid" "List.Implicit"] (inline "5==solid")))
  (t/is (= :operations/incompatible-types (inline "5px == solid")))
  (t/is (= ["true" "Boolean"] (inline "5px==5px")))
  (t/is (= ["false" "Boolean"] (inline "5px==null")))
  (t/is (= ["false" "Boolean"] (inline "{n}==null" {"n" 2})))
  ;; A script: a word after an operator is a variable
  (t/is (= ["7px" "NumberWithUnit.Px"] (script "variable x: Number = 2; return 5px+x;")))
  (t/is (= ["10px" "NumberWithUnit.Px"] (script "variable x: Number = 2; return 5px*x;")))
  (t/is (= ["7" "Number"] (script "variable x: Number = 2; return 5+x;")))
  (t/is (= ["3px" "NumberWithUnit.Px"] (script "variable x: Number = 2; return 5px - x;")))
  (t/is (= ["5 px- 2" "List.Implicit"] (script "variable x: Number = 2; return 5px- x;")))
  ;; Only a whole unit ends before the `-`
  (t/is (= ["5 unknown-x" "List.Implicit"] (inline "5unknown-x")))
  (t/is (= ["5 emem-2px" "List.Implicit"] (inline "5emem-2px")))
  (t/is (= ["5 px3-1" "List.Implicit"] (inline "5px3-1")))
  (t/is (= ["5 px-3" "List.Implicit"] (inline "5 px-3"))))

(t/deftest operators-and-spaces-test
  ;; A token value: an operator is math with operands right before and
  ;; after it, or between spaces
  (t/is (= ["5px" "NumberWithUnit.Px"] (inline "10px-5px")))
  (t/is (= ["5px" "NumberWithUnit.Px"] (inline "10px - 5px")))
  (t/is (= ["6" "Number"] (inline "2*3")))
  (t/is (= ["6" "Number"] (inline "2 * 3")))
  ;; After a space a `+` or `-` is the sign of the next value
  (t/is (= ["10px -5px" "List.Implicit"] (inline "10px -5px")))
  (t/is (= ["0 -4px 0 4px" "List.Implicit"] (inline "0 -4px 0 4px")))
  (t/is (= ["4px -2" "List.Implicit"] (inline "{d} -{n}" {"d" (sym/number-with-unit 4 "px") "n" 2})))
  (t/is (= ["5 -3" "List.Implicit"] (inline "5 -3")))
  (t/is (= ["5px 3" "List.Implicit"] (inline "5px +3")))
  (t/is (= ["-5px -3" "List.Implicit"] (inline "-5px -3")))
  (t/is (= ["-5px" "NumberWithUnit.Px"] (inline "-5px")))
  (t/is (= ["-5px" "NumberWithUnit.Px"] (inline "- 5px")))
  (t/is (= ["-8px" "NumberWithUnit.Px"] (inline "-5px-3")))
  (t/is (= ["-2" "Number"] (inline "-{n}" {"n" 2})))
  (t/is (= ["-3" "Number"] (inline "-(1+2)")))
  (t/is (= ["-3" "Number"] (inline "-abs(3)")))
  (t/is (= ["-6" "Number"] (inline "2 * -3")))
  (t/is (= ["-6" "Number"] (inline "2*-3")))
  (t/is (= ["8px" "NumberWithUnit.Px"] (inline "5px - -3")))
  ;; but inside parentheses, function arguments and brackets every
  ;; operator is math, with any spacing
  (t/is (= ["5px" "NumberWithUnit.Px"] (inline "(10px -5px)")))
  (t/is (= ["5px 2px" "List.Implicit"] (inline "(10px -5px) 2px")))
  (t/is (= ["2px" "NumberWithUnit.Px"] (inline "min(10px -5px, 2px)")))
  (t/is (= ["-2" "Number"] (inline "min(1, -2)")))
  (t/is (= ["6" "Number"] (inline "(2 *3)")))
  (t/is (= ["3" "Number"] (inline "(1+ 2)")))
  (t/is (= ["2px" "NumberWithUnit.Px"] (inline "(5px- 3)")))
  (t/is (= ["false" "Boolean"] (inline "(1 >2)")))
  (t/is (= ["6" "Number"] (inline "min(2 *3, 10)")))
  (t/is (= ["8px" "NumberWithUnit.Px"] (inline "min(5px+ 3, 10px)")))
  (t/is (= ["6" "List"] (inline "[2 *3]")))
  (t/is (= ["6 2 *3" "List.Implicit"] (inline "(2 *3) 2 *3"))
        "after the group operators read by their spaces again")
  ;; There a unit still keeps an operator without an operand, which
  ;; leaves two values in the group, and any other operator is math
  (t/is (= :parser/expected-token-type (inline "(5px+solid)")))
  (t/is (= :interpreter/arithmetic-requires-number (inline "(5+solid)")))
  (t/is (= :interpreter/unary-plus-non-number (inline "[-apple-system, sans-serif]")))
  ;; With a space on one side only, any other operator is part of a word
  (t/is (= ["5 px- 3" "List.Implicit"] (inline "5px- 3")))
  (t/is (= ["5 px+ 3" "List.Implicit"] (inline "5px+ 3")))
  (t/is (= ["5 + 3" "List.Implicit"] (inline "5+ 3")))
  (t/is (= ["2 * 3" "List.Implicit"] (inline "2* 3")))
  (t/is (= ["2 *3" "List.Implicit"] (inline "2 *3")))
  (t/is (= ["4px - 2px" "List.Implicit"] (inline "{d}- 2px" {"d" (sym/number-with-unit 4 "px")})))
  ;; and so is a sign or an operator right before a word
  (t/is (= ["-apple-system" "String"] (inline "-apple-system")))
  (t/is (= ["-apple-system, BlinkMacSystemFont, sans-serif" "List"]
           (inline "-apple-system, BlinkMacSystemFont, sans-serif")))
  (t/is (= ["Arial, -apple-system" "List"] (inline "Arial, -apple-system")))
  (t/is (= ["--my-var" "String"] (inline "--my-var")))
  (t/is (= ["5px -solid" "List.Implicit"] (inline "5px -solid")))
  (t/is (= ["5 +solid" "List.Implicit"] (inline "5 +solid")))
  (t/is (= ["a -b" "List.Implicit"] (inline "a -b")))
  ;; A script reads its operators with any spacing
  (t/is (= ["5px" "NumberWithUnit.Px"] (script "return 10px -5px;")))
  (t/is (= ["8px" "NumberWithUnit.Px"] (script "return 5px+ 3;")))
  (t/is (= ["2px" "NumberWithUnit.Px"] (script "return 5px- 3;")))
  (t/is (= ["6" "Number"] (script "return 2 *3;"))))

(t/deftest math-functions-test
  (t/is (= ["99999999999999" "Number"] (inline "abs(-99999999999999)")))
  (t/is (= ["2.5" "Number"] (inline "average(3,2,3,2)")))
  (t/is (= ["4" "Number"] (inline "ceil(3.1)")))
  (t/is (= ["3" "Number"] (inline "floor(3.1)")))
  (t/is (= ["3" "Number"] (inline "max(3,2,1)")))
  (t/is (= ["1" "Number"] (inline "min(3,2,1)")))
  (t/is (= ["1" "Number"] (inline "mod(3,2)")))
  (t/is (= ["3.14159" "Number"] (inline "round_to(pi(), 5)")))
  (t/is (= ["8" "Number"] (inline "pow(2, 3)")))
  (t/is (= ["9.33" "Number"] (inline "round_to(9.33339, 2)")))
  (t/is (= ["4" "Number"] (inline "round(3.5)")))
  (t/is (= ["3" "Number"] (inline "round(2.51)")))
  (t/is (= ["3" "Number"] (inline "sqrt(9)")))
  (t/is (= ["10" "Number"] (inline "sum(3,2,2,3)"))))

(defn- failure
  "Code and data of the error raised by a token value expression."
  ([text] (failure text nil))
  ([text references]
   (try
     (h/evaluate text references {:mode :inline})
     nil
     (catch #?(:clj Throwable :cljs :default) e
       (if (err/language-error? e)
         (select-keys (ex-data e) [:code :data])
         (throw e))))))

(t/deftest non-finite-numbers-test
  (t/testing "sqrt of a negative number is out of range"
    (t/is (= {:code :functions/argument-out-of-range :data {:function-name "sqrt" :constraint :non-negative}}
             (failure "sqrt(-1)")))
    (t/is (= {:code :functions/argument-out-of-range :data {:function-name "sqrt" :constraint :non-negative}}
             (failure "sqrt(-4px)")))
    (t/is (= ["0" "Number"] (inline "sqrt(0)"))))
  (t/testing "a function result that is not a number or infinite"
    (t/is (= {:code :symbols/non-finite-number :data {:function-name "pow" :value :nan}}
             (failure "pow(-8, 1/3)")))
    (t/is (= {:code :symbols/non-finite-number :data {:function-name "pow" :value :infinity}}
             (failure "pow(0, -1)")))
    (t/is (= {:code :symbols/non-finite-number :data {:function-name "pow" :value :-infinity}}
             (failure "pow(-10, 401)")))
    (t/is (= {:code :symbols/non-finite-number :data {:function-name "exp" :value :infinity}}
             (failure "exp(1000)")))
    (t/is (= {:code :symbols/non-finite-number :data {:function-name "round_to" :value :nan}}
             (failure "round_to(1, 400)")))
    (t/is (= ["-8" "Number"] (inline "pow(-2, 3)"))))
  (t/testing "a sum that is infinite"
    (t/is (= {:code :symbols/non-finite-number :data {:function-name "sum" :value :infinity}}
             (failure "sum({x}, {x})" {"x" 1e308})))
    (t/is (= {:code :symbols/non-finite-number :data {:function-name "sum" :value :infinity}}
             (failure "sum({x} * 1px, {x} * 1px)" {"x" 1e308})))
    (t/is (= ["0" "Number"] (inline "sum({x}, -{x})" {"x" 1e308}))))
  (t/testing "an operator result that is not a number or infinite"
    (t/is (= {:code :symbols/non-finite-number :data {:operator "^" :value :nan}}
             (failure "(-8) ^ (1 / 3)")))
    (t/is (= {:code :symbols/non-finite-number :data {:operator "^" :value :infinity}}
             (failure "10 ^ 400")))
    (t/is (= {:code :symbols/non-finite-number :data {:operator "*" :value :infinity}}
             (failure "{x} * {x}" {"x" 1e200})))
    (t/is (= {:code :symbols/non-finite-number :data {:operator "*" :value :-infinity}}
             (failure "{x} * -{x}px" {"x" 1e200})))
    (t/is (= {:code :symbols/non-finite-number :data {:operator "+" :value :infinity}}
             (failure "{x} + {x}" {"x" 1e308})))
    (t/is (= {:code :symbols/non-finite-number :data {:operator "+" :value :infinity}}
             (failure "{x}px + {x}px" {"x" 1e308})))
    (t/is (= {:code :symbols/non-finite-number :data {:operator "-" :value :-infinity}}
             (failure "-{x} - {x}" {"x" 1e308})))
    (t/is (= {:code :symbols/non-finite-number :data {:operator "/" :value :infinity}}
             (failure "{x} / 0.5" {"x" 1.7e308})))
    (t/is (= {:code :symbols/non-finite-number :data {:operator "/" :value :-infinity}}
             (failure "{x}px / -0.5" {"x" 1.7e308}))))
  (t/testing "a number literal too large for a double"
    (t/is (= {:code :symbols/non-finite-number :data {:value :infinity}}
             (failure (apply str (repeat 400 "9")))))))

(t/deftest control-flow-test
  (t/is (= ["10" "Number"] (script "variable x: Number = 0;
variable y: Number = 5;
if(x < y && true) [
    x = 10;
];
return x;")))
  (t/is (= ["true" "Boolean"] (script "variable x: Number = 10;
 if(x == 5) [
   return false;
] elif (x==10) [ return true;] else [return false;];
return false;")))
  (t/is (= :parser/condition-must-be-boolean (script "variable x: Number = 10;
 if(x == 5) [
   return false;
] elif (x=10) [ return true;] else [return false;];
return false;")))
  (t/is (= ["true" "Boolean"] (script "variable not_result: boolean = {a} != {b} && !{b} ; return not_result;" {"a" true "b" false})))
  (t/is (= ["true" "Boolean"] (script "variable a_boolean: Boolean = true;
variable another_boolean: Boolean = false;

if(a_boolean == true) [
    return true;
]

return false;")))
  (t/is (= ["10" "Number"] (script "variable x: Number = 0; if(false) [ x = 5; ] else [ x = 10; ]; return x;")))
  (t/is (= :interpreter/max-iterations-exceeded (script "variable j: Number = 0; while(true) [ j = j + 1; ]; return j;")))
  (t/is (= :interpreter/while-condition-not-boolean (script "variable i: Number = 0; while(5) [ i = i + 1; ]; return i;")))
  (t/is (= ["3px" "NumberWithUnit.Px"] (script "variable i: NumberWithUnit = 0px;
variable j: Number = 0;
while(i < 3) [
    j = 0;
    while(j < 2) [
        j = j + 1;
    ];
    i = i + 1;
];
return i;"))))

(t/deftest list-methods-test
  (t/is (= ["1, 2, 3, 4" "List"] (script "variable x: List = 1, 2; x.append(3).append(4); return x;")))
  (t/is (= :symbols/index-out-of-range (script "variable x: List = 1, 2, 3; x.delete(5); return x;")))
  (t/is (= ["2" "Number"] (script "variable x: List = 1, 2, 3, 4; variable idx: Number = x.index(3); return idx;")))
  (t/is (= ["1, 2, 3" "List"] (script "variable x: List = 1, 2; x.append(3); return x")))
  (t/is (= ["1, 2, 3" "List"] (script "variable x: List = 1, 2, 3; return x;")))
  (t/is (= ["1, 2, 4" "List"] (script "variable x: List = 1, 2, 3, 4; x.delete(2); return x;")))
  (t/is (= ["1, 2, 3, 4" "List"] (script "variable x: List = 1, 2; variable y: List = 3, 4; x.extend(y); return x;")))
  (t/is (= ["-1" "Number"] (script "variable x: List = 1, 2, 3, 4; variable idx: Number = x.index(5); return idx;")))
  (t/is (= ["1, 2, 3, 4" "List"] (script "variable x: List = 1, 2, 4; x.insert(2, 3); return x;")))
  (t/is (= :symbols/index-out-of-range (script "variable x: List = 1, 2, 3; x.insert(5, 4); return x;")))
  (t/is (= ["4" "Number"] (script "variable x: List = 1, 2, 3, 4; variable len: Number = x.length(); return len;")))
  ;; list strings print without quotes
  (t/is (= ["1, hello, true" "List"] (script "variable x: List = 1, \"hello\", true; return x;"))))

(t/deftest dictionary-methods-test
  (t/is (= ["1" "Number"] (script "variable x: Dictionary;
   x.set(a, 1);
   x.set(b, 2); x.set(dict, x); 
return x.get(dict).get(a);")))
  (t/is (= ["0" "Number"] (script "variable x: Dictionary; x.set(a, 1); x.set(b, 2); x.clear(); return x.length();")))
  (t/is (= ["1" "Number"] (script "variable x: Dictionary;
   x.set(a, 1);
   x.set(b, 2);  x.delete(b); 
return x.length();")))
  (t/is (= ["1" "Number"] (script "variable a: Number = 1;
variable x: Dictionary;
x.set('a', a);
a = 2;
return x.get('a');")))
  (t/is (= ["1" "Number"] (script "variable x: Dictionary; x.set(\"a\", 1); x.set(\"b\", 2); return x.get(a);")))
  (t/is (= ["true" "Boolean"] (script "variable x: Dictionary; x.set(a, 1); x.set(b, 2); return x.key_exists(a);")))
  (t/is (= ["false" "Boolean"] (script "variable x: Dictionary; x.set(a, 1); x.set(b, 2); return x.key_exists(z);")))
  (t/is (= ["a, b" "List"] (script "variable x: Dictionary; x.set(a, 1); x.set(b, 2); return x.keys();"))))

(t/deftest color-scripts-test
  (t/is (= ["255, 87, 51" "List"] (script "variable color_parts: List = {COLOR}.to_string().split(\"#\");
variable color: List = color_parts.get(1).split();
variable length: Number = color.length();
variable rgb: List = 0, 0, 0;
if(length == 3) [
    rgb.update(0, parse_int(color.get(0).concat(color.get(0)), 16));
    rgb.update(1, parse_int(color.get(1).concat(color.get(1)), 16));
    rgb.update(2, parse_int(color.get(2).concat(color.get(2)), 16));
] else [
    rgb.update(0, parse_int(color.get(0).concat(color.get(1)), 16));
    rgb.update(1, parse_int(color.get(2).concat(color.get(3)), 16));
    rgb.update(2, parse_int(color.get(4).concat(color.get(5)), 16));
];

return rgb;" {"COLOR" "#FF5733"})))
  (t/is (= ["1, 0, 0" "List"] (script "variable rgb: List = {r}, {g}, {b};
variable rgb_linear: List = 0, 0, 0;
variable gamma: Number = 2.4;

// Convert RGB to linear RGB
variable r: Number = rgb.get(0) / 255;
variable g: Number = rgb.get(1) / 255;
variable b: Number = rgb.get(2) / 255;

// Process red channel
if(r <= 0.03928) [
    rgb_linear.update(0, r / 12.92);
] else [
    rgb_linear.update(0, pow((r + 0.055) / 1.055, gamma));
];

// Process green channel
if(g <= 0.03928) [
    rgb_linear.update(1, g / 12.92);
] else [
    rgb_linear.update(1, pow((g + 0.055) / 1.055, gamma));
];

// Process blue channel
if(b <= 0.03928) [
    rgb_linear.update(2, b / 12.92);
] else [
    rgb_linear.update(2, pow((b + 0.055) / 1.055, gamma));
];

return rgb_linear;" {"r" 255 "g" 0 "b" 0}))))

(t/deftest type-function-test
  (t/is (= ["boolean" "String"] (script "return type(true)")))
  ;; type() returns the qualified type
  (t/is (= ["color.hex" "String"] (script "variable a_color: Color = #333;return type(a_color)")))
  (t/is (= ["number" "String"] (script "return type(2.4);")))
  (t/is (= ["string" "String"] (script "return type(\"abc\")")))
  (t/is (= ["string" "String"] (script "variable a_string: String = abc;return type(a_string)"))))

(t/deftest null-values-test
  (t/is (= ["null" "Boolean"] (script "variable x: Boolean; return x;")))
  ;; a null unit prints as nullpx, a null color as an empty string
  (t/is (= ["nullpx" "NumberWithUnit.Px"] (script "variable x: NumberWithUnit; return x;")))
  ;; a null unit prints as nullpx, a null color as an empty string
  (t/is (= ["" "Color"] (script "variable x: Color; return x;")))
  ;; a null unit prints as nullpx, a null color as an empty string
  (t/is (= ["" "Color.Hex"] (script "variable x: Color.Hex; return x;")))
  (t/is (= ["null" "Null"] (script "variable dict: Dictionary; return dict.get(\"nonexistent\");")))
  (t/is (= ["null" "String"] (script "variable dict: Dictionary; variable str: String = dict.get(\"foo\"); return str;")))
  (t/is (= ["null" "Number"] (script "variable dict: Dictionary; variable num: Number = dict.get(\"foo\"); return num;")))
  (t/is (= ["null" "Boolean"] (script "variable dict: Dictionary; variable bool: Boolean = dict.get(\"foo\"); return bool;")))
  ;; a null unit prints as nullpx, a null color as an empty string
  (t/is (= ["nullpx" "NumberWithUnit.Px"] (script "variable dict: Dictionary; variable nwu: NumberWithUnit = dict.get(\"foo\"); return nwu;")))
  ;; a null unit prints as nullpx, a null color as an empty string
  (t/is (= ["" "Color"] (script "variable dict: Dictionary; variable color: Color = dict.get(\"foo\"); return color;")))
  ;; a null unit prints as nullpx, a null color as an empty string
  (t/is (= ["" "Color.Hex"] (script "variable dict: Dictionary; variable hex: Color.Hex = dict.get(\"foo\"); return hex;")))
  ;; an empty list prints as an empty string
  (t/is (= ["" "List"] (script "variable list: List; return list;")))
  (t/is (= ["{}" "Dictionary"] (script "variable dict: Dictionary; return dict;")))
  (t/is (= ["null" "String"] (script "variable a: String; return a;")))
  (t/is (= ["null" "Boolean"] (script "variable c: Dictionary;
variable foo: Boolean = c.get(\"nonexistent\");
return foo;")))
  ;; a null unit prints as nullpx, a null color as an empty string
  (t/is (= ["" "Color"] (script "variable c: Dictionary; variable foo: Color = c.get(\"nonexistent\"); return foo;")))
  (t/is (= ["null" "Number"] (script "variable c: Dictionary; variable foo: Number = c.get(\"nonexistent\"); return foo;")))
  ;; a null unit prints as nullpx, a null color as an empty string
  (t/is (= ["nullpx" "NumberWithUnit.Px"] (script "variable c: Dictionary;
variable foo: NumberWithUnit = c.get(\"nonexistent\");
return foo;")))
  (t/is (= ["null" "String"] (script "variable c: Dictionary; variable foo: String = c.get(\"nonexistent\"); return foo;")))
  (t/is (= ["null" "Null"] (script "return null;"))))

(t/deftest null-equality-test
  (t/is (= ["false" "Boolean"] (script "variable a: String = \"hello\"; return a == null;")))
  (t/is (= ["true" "Boolean"] (script "variable a: String = \"hello\"; return a != null;")))
  (t/is (= ["false" "Boolean"] (inline "null != null")))
  (t/is (= ["true" "Boolean"] (script "variable x: String; return x == null;")))
  (t/is (= ["true" "Boolean"] (script "variable x: Boolean; return x == null;")))
  (t/is (= ["true" "Boolean"] (script "variable x: NumberWithUnit; return x == null;")))
  (t/is (= ["true" "Boolean"] (script "variable x: Color; return x == null;")))
  (t/is (= ["true" "Boolean"] (script "variable x: Color.Hex; return x == null;")))
  (t/is (= ["false" "Boolean"] (script "variable x: String = \"hello\"; return x == null;")))
  (t/is (= ["false" "Boolean"] (script "variable x: Number = 42; return x == null;")))
  (t/is (= ["false" "Boolean"] (script "variable x: Boolean = true; return x == null;")))
  (t/is (= ["false" "Boolean"] (script "variable x: NumberWithUnit = 10px; return x == null;")))
  (t/is (= ["false" "Boolean"] (script "variable x: Color = #ff0000; return x == null;")))
  (t/is (= ["false" "Boolean"] (script "variable x: List; return x == null;")))
  (t/is (= ["false" "Boolean"] (script "variable x: List = 1, 2, 3; return x == null;")))
  (t/is (= ["false" "Boolean"] (script "variable x: Dictionary; return x == null;")))
  (t/is (= ["false" "Boolean"] (script "variable dict: Dictionary; dict.set(\"key\", \"value\"); return dict == null;")))
  (t/is (= ["false" "Boolean"] (script "variable x: String; return x != null;")))
  (t/is (= ["true" "Boolean"] (script "variable x: String = \"hello\"; return x != null;")))
  (t/is (= ["true" "Boolean"] (script "variable x: List; return x != null;")))
  (t/is (= ["true" "Boolean"] (script "variable x: Dictionary; return x != null;")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary; variable value: String = dict.get(\"nonexistent\"); return value == null;")))
  (t/is (= ["true" "Boolean"] (script "variable a: String; variable b: Number; variable c: List; return (a == null) && (b == null) && (c != null);")))
  (t/is (= ["is null" "String"] (script "variable a: String; if (a == null) [ return \"is null\"; ] else [ return \"not null\"; ];")))
  (t/is (= ["not null" "String"] (script "variable a: String = \"hello\"; if (a == null) [ return \"is null\"; ] else [ return \"not null\"; ];")))
  (t/is (= ["true" "Boolean"] (script "variable a: Number; return a == null;")))
  (t/is (= ["true" "Boolean"] (script "variable a: String; return a == null;")))
  (t/is (= ["false" "Boolean"] (script "variable a: String; return a != null;")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary; variable nullStr: String = dict.get(\"foo\"); variable emptyStr: String; return nullStr == emptyStr;")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary; variable nullNum: Number = dict.get(\"foo\"); variable emptyNum: Number; return nullNum == emptyNum;")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary; variable nullBool: Boolean = dict.get(\"foo\"); variable emptyBool: Boolean; return nullBool == emptyBool;")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary; variable nullUnit: NumberWithUnit = dict.get(\"foo\"); variable emptyUnit: NumberWithUnit; return nullUnit == emptyUnit;")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary; variable nullColor: Color = dict.get(\"foo\"); variable emptyColor: Color; return nullColor == emptyColor;")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary; variable nullHex: Color.Hex = dict.get(\"foo\"); variable emptyHex: Color.Hex; return nullHex == emptyHex;")))
  (t/is (= ["false" "Boolean"] (script "variable dict: Dictionary; variable nullStr: String = dict.get(\"foo\"); variable emptyStr: String; return nullStr != emptyStr;")))
  (t/is (= ["false" "Boolean"] (script "variable dict: Dictionary; variable nullStr: String = dict.get(\"foo\"); variable valueStr: String = \"hello\"; return nullStr == valueStr;")))
  (t/is (= ["false" "Boolean"] (script "variable dict: Dictionary; variable nullNum: Number = dict.get(\"foo\"); variable valueNum: Number = 42; return nullNum == valueNum;")))
  (t/is (= ["false" "Boolean"] (script "variable dict: Dictionary; variable nullBool: Boolean = dict.get(\"foo\"); variable valueBool: Boolean = true; return nullBool == valueBool;")))
  (t/is (= ["false" "Boolean"] (script "variable dict: Dictionary; variable nullUnit: NumberWithUnit = dict.get(\"foo\"); variable valueUnit: NumberWithUnit = 10px; return nullUnit == valueUnit;")))
  (t/is (= ["false" "Boolean"] (script "variable dict: Dictionary; variable nullColor: Color = dict.get(\"foo\"); variable valueColor: Color = #ff0000; return nullColor == valueColor;")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary; variable nullStr1: String = dict.get(\"foo\"); variable nullStr2: String = dict.get(\"bar\"); return nullStr1 == nullStr2;")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary; variable nullStr: String = dict.get(\"foo\"); variable emptyStr: String; variable valueStr: String = \"test\"; return (nullStr == emptyStr) && (nullStr != valueStr);")))
  (t/is (= ["both null" "String"] (script "variable dict: Dictionary; variable nullStr: String = dict.get(\"foo\"); variable emptyStr: String; if (nullStr == emptyStr) [ return \"both null\"; ] else [ return \"not equal\"; ];")))
  (t/is (= ["not equal" "String"] (script "variable dict: Dictionary; variable nullStr: String = dict.get(\"foo\"); variable valueStr: String = \"hello\"; if (nullStr == valueStr) [ return \"equal\"; ] else [ return \"not equal\"; ];")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary; variable nullStr: String = dict.get(\"foo\"); variable nullNum: Number = dict.get(\"bar\"); return nullStr == null && nullNum == null;")))
  (t/is (= ["true" "Boolean"] (script "variable dict1: Dictionary; variable dict2: Dictionary; variable null1: String = dict1.get(\"missing1\"); variable null2: String = dict2.get(\"missing2\"); return null1 == null2;")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary; variable result: String = dict.get(\"nonexistent1\"); variable result2: String = dict.get(\"nonexistent2\"); return result == result2 && result == null;")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary;
variable retrieved: Color = dict.get(\"nonexistent\");
return retrieved == null;")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary;
variable retrieved: Number = dict.get(\"nonexistent\");
return retrieved == null;")))
  (t/is (= ["true" "Boolean"] (script "variable dict: Dictionary;
variable retrieved: String = dict.get(\"nonexistent\");
return retrieved == null;"))))

(t/deftest null-ordering-test
  (t/is (= :operations/ordering-with-null (inline "null > 5")))
  (t/is (= :operations/ordering-with-null (inline "null < 5")))
  (t/is (= :operations/ordering-with-null (inline "null >= 5")))
  (t/is (= :operations/ordering-with-null (inline "null <= 5")))
  (t/is (= :operations/ordering-with-null (inline "5 > null")))
  (t/is (= :operations/ordering-with-null (inline "5 < null")))
  (t/is (= :operations/ordering-with-null (inline "5 >= null")))
  (t/is (= :operations/ordering-with-null (inline "5 <= null")))
  (t/is (= :operations/ordering-with-null (inline "null > null")))
  (t/is (= :operations/ordering-with-null (inline "null < null")))
  (t/is (= :operations/ordering-with-null (inline "null >= null")))
  (t/is (= :operations/ordering-with-null (inline "null <= null")))
  (t/is (= :operations/ordering-with-null (script "variable a: Number; return a > 42;")))
  (t/is (= :operations/ordering-with-null (script "variable a: Number; return a < 42;")))
  (t/is (= :operations/ordering-with-null (script "variable a: NumberWithUnit; return a > 10px;")))
  (t/is (= :operations/ordering-with-null (script "variable a: NumberWithUnit; return a < 10px;")))
  (t/is (= :operations/ordering-with-null (script "variable a: Number; variable b: Number; return a < b;")))
  (t/is (= :operations/ordering-with-null (script "variable dict: Dictionary; variable nullValue: String = dict.get(\"nonexistent\"); return nullValue > \"test\";")))
  (t/is (= :operations/ordering-with-null (script "variable a: Number; if (a > 0) [ return \"positive\"; ] else [ return \"not positive\"; ];")))
  (t/is (= :operations/ordering-with-null (script "return null > null;")))
  (t/is (= :operations/ordering-with-null (script "variable a: String = \"test\"; return a > null;")))
  (t/is (= :operations/ordering-with-null (script "variable a: String; return a > \"test\";")))
  (t/is (= :operations/ordering-with-null (script "variable a: Boolean; return a >= true;")))
  (t/is (= :operations/ordering-with-null (script "variable a: Number; return a < 42;")))
  (t/is (= :operations/ordering-with-null (script "variable a: NumberWithUnit; return a <= 10px;"))))
