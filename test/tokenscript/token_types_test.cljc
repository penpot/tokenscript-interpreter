;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns tokenscript.token-types-test
  "The bundled token type schemas, validated through `tokenscript.core/build`."
  (:require
   [clojure.test :as t]
   [tokenscript.config :as config]
   [tokenscript.core :as tsc]
   [tokenscript.lexer :as lex]
   [tokenscript.symbols :as sym]
   [tokenscript.token-types :as token-types]
   [tokenscript.validation :as validation]))

(defn- issues
  "`{name [[code path] ..]}` of the validation issues of `tokens`
  (`{name [value type]}`), built with the bundled schemas or `config`."
  ([tokens] (issues nil tokens))
  ([config tokens]
   (let [data (into {} (map (fn [[k [v type]]] [k (cond-> {:value v} type (assoc :type type))])) tokens)
         res  (tsc/build data (when config {:config config}))]
     (into {} (map (fn [k] [k (mapv (juxt :code :path) (get-in res [:issues k]))])) (keys tokens)))))

(defn- codes
  ([tokens] (codes nil tokens))
  ([config tokens]
   (update-vals (issues config tokens) #(mapv first %))))

(t/deftest numeric-types-test
  (t/is (= {"ok" [] "plain" [] "rem" [] "glued" ["INVALID_DIMENSION_TYPE"]
            "list" ["INVALID_DIMENSION_TYPE"] "color" ["INVALID_DIMENSION_TYPE"]}
           (codes {"ok" ["8px" "dimension"]
                   "plain" ["8" "dimension"]
                   "rem" ["{plain} * 1rem" "dimension"]
                   "glued" ["1foo" "dimension"]
                   "list" ["1 2" "dimension"]
                   "color" ["#fff" "dimension"]})))
  (t/testing "every numeric type has its own code"
    (t/is (= {"a" ["INVALID_SIZING_TYPE"] "b" ["INVALID_SPACING_TYPE"]
              "c" ["INVALID_BORDER_RADIUS_TYPE"] "d" ["INVALID_FONT_SIZE_TYPE"]
              "e" ["INVALID_LETTER_SPACING_TYPE"] "f" ["INVALID_LINE_HEIGHT_TYPE"]
              "g" ["INVALID_ROTATION_TYPE"]}
             (codes {"a" ["x" "sizing"] "b" ["x" "spacing"] "c" ["x" "borderRadius"]
                     "d" ["x" "fontSizes"] "e" ["x" "letterSpacing"] "f" ["x" "lineHeights"]
                     "g" ["x" "rotation"]}))))
  (t/testing "type names are case insensitive"
    (t/is (= {"x" ["INVALID_DIMENSION_TYPE"]} (codes {"x" ["1foo" "Dimension"]})))))

(t/deftest rotation-test
  (t/is (= {"plain" [] "deg" [] "turn" [] "rad" [] "grad" [] "word" ["INVALID_ROTATION_TYPE"]}
           (codes {"plain" ["90" "rotation"] "deg" ["90deg" "rotation"]
                   "turn" ["0.25turn" "rotation"] "rad" ["1rad" "rotation"]
                   "grad" ["100grad" "rotation"] "word" ["quarter" "rotation"]}))))

(t/deftest number-test
  (t/is (= {"ok" [] "unit" ["INVALID_NUMBER_UNIT"] "string" ["INVALID_NUMBER_TYPE"]}
           (codes {"ok" ["1.5" "number"] "unit" ["10px" "number"] "string" ["abc" "number"]}))))

(t/deftest border-width-test
  (t/is (= {"ok" [] "negative" ["INVALID_BORDER_WIDTH_NEGATIVE"] "string" ["INVALID_BORDER_WIDTH_TYPE"]
            "percent" ["INVALID_BORDER_WIDTH_UNIT"]}
           (codes {"ok" ["2px" "borderWidth"] "negative" ["-1" "borderWidth"] "string" ["thin" "borderWidth"]
                   "percent" ["10%" "borderWidth"]}))))

(t/deftest units-test
  (t/testing "lengths and percentages take any length unit or %"
    (t/is (= {"px" [] "rem" [] "em" [] "vw" [] "pt" [] "ch" [] "percent" []}
             (codes {"px" ["8px" "sizing"] "rem" ["1rem" "fontSizes"] "em" ["1em" "letterSpacing"]
                     "vw" ["50vw" "dimension"] "pt" ["12pt" "spacing"] "ch" ["2ch" "lineHeights"]
                     "percent" ["50%" "borderRadius"]}))))
  (t/testing "an angle or a time is not a length"
    (t/is (= {"a" ["INVALID_DIMENSION_UNIT"] "b" ["INVALID_SIZING_UNIT"] "c" ["INVALID_SPACING_UNIT"]
              "d" ["INVALID_BORDER_RADIUS_UNIT"] "e" ["INVALID_FONT_SIZE_UNIT"]
              "f" ["INVALID_LETTER_SPACING_UNIT"] "g" ["INVALID_LINE_HEIGHT_UNIT"]}
             (codes {"a" ["8deg" "dimension"] "b" ["2s" "sizing"] "c" ["10ms" "spacing"]
                     "d" ["4deg" "borderRadius"] "e" ["12deg" "fontSizes"] "f" ["1s" "letterSpacing"]
                     "g" ["12deg" "lineHeights"]}))))
  (t/testing "every unit of the lexer but angles, times and % is a length of every length type"
    ;; The scripts list the length units themselves: a unit added to the
    ;; lexer fails here until the scripts say whether it is a length
    (let [lengths (remove #{"deg" "turn" "rad" "grad" "s" "ms" "%"} lex/supported-formats)
          types ["dimension" "sizing" "spacing" "borderRadius" "borderWidth"
                 "fontSizes" "letterSpacing" "lineHeights"]]
      (t/is (= {} (into {}
                        (remove (comp empty? val))
                        (codes (into {} (for [t types u lengths] [(str t "-" u) [(str "1" u) t]]))))))
      (t/testing "and % of all but borderWidth"
        (t/is (= (assoc (zipmap types (repeat [])) "borderWidth" ["INVALID_BORDER_WIDTH_UNIT"])
                 (codes (into {} (map (fn [t] [t ["50%" t]])) types)))))))
  (t/testing "a length, a percentage or a time is not a rotation"
    (t/is (= {"plain" [] "px" ["INVALID_ROTATION_UNIT"] "percent" ["INVALID_ROTATION_UNIT"]
              "time" ["INVALID_ROTATION_UNIT"]}
             (codes {"plain" ["-90" "rotation"] "px" ["12px" "rotation"]
                     "percent" ["10%" "rotation"] "time" ["1s" "rotation"]}))))
  (t/testing "the resolved value is checked, not the written one"
    (t/is (= {"base" [] "angle" ["INVALID_SIZING_UNIT"]}
             (codes {"base" ["8" "sizing"] "angle" ["{base} * 1deg" "sizing"]})))))

(def ^:private px-rem
  {"px" "px" "rem" "px"})

(def ^:private px-rem-config
  (config/accept-units (tsc/default-config)
                       {"dimension" px-rem
                        "borderWidth" (assoc px-rem "%" "%")
                        "lineHeights" (assoc px-rem "%" "%")}))

(t/deftest accepted-units-test
  (t/testing "a type takes only the units the caller gives it"
    (t/is (= {"px" [] "rem" [] "plain" [] "em" ["INVALID_UNIT"] "percent" ["INVALID_UNIT"]}
             (codes px-rem-config {"px" ["8px" "dimension"] "rem" ["1rem" "dimension"]
                                   "plain" ["8" "dimension"] "em" ["1em" "dimension"]
                                   "percent" ["50%" "dimension"]}))))
  (t/testing "the issue names the unit and the units the type takes"
    (t/is (= {:unit "vw" :units ["px" "rem"] :token-type "dimension"}
             (-> (tsc/build {"x" {:value "2vw" :type "dimension"}} {:config px-rem-config})
                 (get-in [:issues "x" 0 :data])))))
  (t/testing "the unit is checked before the type's script"
    (t/is (= {"angle" ["INVALID_UNIT"] "negative-em" ["INVALID_UNIT"]}
             (codes px-rem-config {"angle" ["4deg" "dimension"]
                                   "negative-em" ["-1em" "lineHeights"]}))))
  (t/testing "the type's own checks still run on the units it takes"
    (t/is (= {"percent" ["INVALID_BORDER_WIDTH_UNIT"] "negative" ["INVALID_LINE_HEIGHT_NEGATIVE"]}
             (codes px-rem-config {"percent" ["10%" "borderWidth"]
                                   "negative" ["-1rem" "lineHeights"]}))))
  (t/testing "the fields of a composite are checked as their types"
    (t/is (= {"ok" []
              "bad" [["INVALID_UNIT" ["lineHeight"]]]
              "shadow" [["INVALID_UNIT" [0 "blur"]]]}
             (-> (issues px-rem-config
                         {"ok" [{"fontSize" "16" "lineHeight" "150%"} "typography"]
                          "bad" [{"fontSize" "16" "lineHeight" "1.5em"} "typography"]
                          "shadow" [[{"offsetX" "0" "offsetY" "4px" "blur" "1em" "spread" "0" "color" "#000"}]
                                    "shadow"]})
                 (update-vals (fn [is] (mapv (fn [[code path]] [code (vec path)]) is)))))))
  (t/testing "types without units take what their scripts take"
    (t/is (= {"em" [] "vw" []}
             (codes px-rem-config {"em" ["1em" "sizing"] "vw" ["2vw" "fontSizes"]}))))
  (t/testing "a config with other units is not answered from the cache of this one"
    (t/is (= {"em" ["INVALID_UNIT"]} (codes px-rem-config {"em" ["1em" "dimension"]})))
    (t/is (= {"em" []} (codes (config/accept-units px-rem-config {"dimension" {"em" "em"}})
                              {"em" ["1em" "dimension"]})))))

(defn- config-error
  [f]
  (try
    (f)
    nil
    (catch #?(:clj Exception :cljs :default) e
      (select-keys (ex-data e) [:code :data]))))

(t/deftest accept-units-conversions-test
  (t/testing "a unit kept as it is needs no unit schema"
    (t/is (some? (config/accept-units (tsc/default-config) {"dimension" {"em" "em"}}))))
  (t/testing "a target the unit registry can't reach is a config error"
    (t/is (= {:code :config/invalid-specification
              :data {:kind "token-units" :token-type "dimension" :unit "deg" :target "px"
                     :reason :no-conversion}}
             (config-error #(config/accept-units (tsc/default-config) {"dimension" {"deg" "px"}}))))
    (t/is (= {:code :config/invalid-specification
              :data {:kind "token-units" :token-type "dimension" :unit "pt" :target "px"
                     :reason :unknown-unit}}
             (config-error #(config/accept-units (tsc/default-config) {"dimension" {"pt" "px"}}))))))

(t/deftest negative-test
  (t/is (= {"a" ["INVALID_SIZING_NEGATIVE"] "b" ["INVALID_BORDER_RADIUS_NEGATIVE"]
            "c" ["INVALID_FONT_SIZE_NEGATIVE"] "d" ["INVALID_LINE_HEIGHT_NEGATIVE"]
            "zero" []}
           (codes {"a" ["-12px" "sizing"] "b" ["-4" "borderRadius"] "c" ["-1rem" "fontSizes"]
                   "d" ["-1.5" "lineHeights"] "zero" ["0" "sizing"]})))
  (t/testing "the unit is checked before the sign"
    (t/is (= {"r" ["INVALID_BORDER_RADIUS_UNIT"] "s" ["INVALID_SIZING_UNIT"]
              "f" ["INVALID_FONT_SIZE_UNIT"] "l" ["INVALID_LINE_HEIGHT_UNIT"]}
             (codes {"r" ["-4deg" "borderRadius"] "s" ["-2s" "sizing"]
                     "f" ["-1deg" "fontSizes"] "l" ["-3ms" "lineHeights"]}))))
  (t/testing "offsets, gaps and letter spacing may be negative"
    (t/is (= {"dimension" [] "spacing" [] "letter" []}
             (codes {"dimension" ["-8px" "dimension"] "spacing" ["-4px" "spacing"]
                     "letter" ["-0.5px" "letterSpacing"]})))))

(t/deftest opacity-test
  (t/is (= {"ok" [] "percent" [] "big" ["INVALID_OPACITY_RANGE"] "big-percent" ["INVALID_OPACITY_RANGE"]
            "negative" ["INVALID_OPACITY_RANGE"] "px" ["INVALID_OPACITY_TYPE"]}
           (codes {"ok" ["0.5" "opacity"] "percent" ["50%" "opacity"] "big" ["2" "opacity"]
                   "big-percent" ["150%" "opacity"] "negative" ["-0.5" "opacity"] "px" ["1px" "opacity"]})))
  (t/testing "NaN never reaches the range check, which it would pass"
    (t/is (= {"sqrt" [:functions/argument-out-of-range] "pow" [:symbols/non-finite-number]}
             (codes {"sqrt" ["sqrt(-1)" "opacity"] "pow" ["pow(-8, 1/3)" "opacity"]})))))

(t/deftest color-test
  (t/is (= {"hex" [] "function" [] "number" ["INVALID_COLOR_TYPE"]}
           (codes {"hex" ["#fff" "color"] "function" ["lighten(#ff0000, 0.1)" "color"] "number" ["8" "color"]}))))

(t/deftest text-test
  (t/is (= {"case" [] "case-upper" [] "case-bad" ["INVALID_TEXT_CASE_VALUE"]
            "decoration" [] "decoration-number" ["INVALID_TEXT_DECORATION_TYPE"]}
           (codes {"case" ["uppercase" "textCase"] "case-upper" ["Capitalize" "textCase"]
                   "case-bad" ["wat" "textCase"]
                   "decoration" ["underline" "textDecoration"] "decoration-number" ["5" "textDecoration"]}))))

(t/deftest fonts-test
  (t/is (= {"name" [] "number" [] "words" [] "big" ["INVALID_FONT_WEIGHT_RANGE"]
            "family" [] "families" [] "family-number" ["INVALID_FONT_FAMILY_TYPE"]}
           (codes {"name" ["bold" "fontWeights"] "number" ["700" "fontWeights"]
                   "words" ["700 italic" "fontWeights"] "big" ["1200" "fontWeights"]
                   "family" ["Inter" "fontFamilies"] "families" ["Inter, sans-serif" "fontFamilies"]
                   "family-number" ["8" "fontFamilies"]}))))

(t/deftest typography-test
  (t/is (= {"ok" [] "bad-field" [["INVALID_FONT_SIZE_TYPE" ["fontSize"]]]
            "number" [["INVALID_TYPOGRAPHY_TYPE" []]]}
           (update-vals (issues {"ok" [{"fontSize" "16" "lineHeight" "1.5" "fontWeight" "bold"} "typography"]
                                 "bad-field" [{"fontSize" "1foo" "lineHeight" "1.5"} "typography"]
                                 "number" ["8" "typography"]})
                        (fn [is] (mapv (fn [[code path]] [code (vec path)]) is)))))
  (t/testing "field names match in kebab case too"
    (t/is (= {"x" [["INVALID_LINE_HEIGHT_TYPE" ["lineHeight"]]]}
             (issues {"x" [{"font-size" "16" "line-height" "#fff"} "typography"]}))))
  (t/testing "fields get the unit and sign checks of their types"
    (t/is (= #{["INVALID_FONT_SIZE_NEGATIVE" ["fontSize"]] ["INVALID_LINE_HEIGHT_UNIT" ["lineHeight"]]}
             (->> (get (issues {"x" [{"fontSize" "-16" "lineHeight" "2deg"} "typography"]}) "x")
                  (into #{} (map (fn [[code path]] [code (vec path)]))))))))

(t/deftest shadow-test
  (let [shadow (fn [blur] [{"offsetX" "0" "offsetY" "4" "blur" blur "spread" "0" "color" "#000"}])]
    (t/is (= {"ok" [] "bad-field" [["INVALID_DIMENSION_TYPE" [0 "blur"]]] "number" [["INVALID_SHADOW_TYPE" []]]}
             (update-vals (issues {"ok" [(shadow "8") "shadow"]
                                   "bad-field" [(shadow "#000") "shadow"]
                                   "number" ["8" "shadow"]})
                          (fn [is] (mapv (fn [[code path]] [code (vec path)]) is)))))))

(t/deftest gradient-test
  (let [stops [{"color" "#f00" "position" "0"} {"color" "{blue}" "position" "100%"}]
        gradient (fn [fields] [(merge {"kind" "linear" "stops" stops} fields) "gradient"])
        with-stop (fn [stop] (gradient {"stops" (conj stops stop)}))
        issues (fn [tokens]
                 (-> (issues (assoc tokens "blue" ["#00f" "color"]))
                     (dissoc "blue")
                     (update-vals (fn [is] (mapv (fn [[code path]] [code (vec path)]) is)))))]
    (t/is (= {"plain" [] "angled" [] "round" [] "alias" [] "function" []}
             (issues {"plain" (gradient {})
                      "angled" (gradient {"angle" "45 * 2"})
                      "round" (gradient {"kind" "radial"})
                      "alias" ["{plain}" "gradient"]
                      "function" ["linear-gradient(90deg, {blue} 0%, #f00 100%)" "gradient"]})))
    (t/testing "the value is a dictionary with a kind"
      (t/is (= {"number" [["INVALID_GRADIENT_TYPE" []]]
                "word" [["INVALID_GRADIENT_TYPE" []]]
                "list" [["INVALID_GRADIENT_TYPE" []]]
                "cone" [["INVALID_GRADIENT_KIND" []]]
                "no-kind" [["INVALID_GRADIENT_KIND" []]]}
               (issues {"number" ["8" "gradient"]
                        "word" ["linear" "gradient"]
                        "list" [stops "gradient"]
                        "cone" (gradient {"kind" "conic"})
                        "no-kind" [{"stops" stops} "gradient"]}))))
    (t/testing "at least two stops, each with a color and a position"
      (t/is (= {"one" [["INVALID_GRADIENT_STOPS" []]]
                "no-stops" [["INVALID_GRADIENT_STOPS" []]]
                "no-color" [["INVALID_GRADIENT_STOPS" []]]
                "no-position" [["INVALID_GRADIENT_STOPS" []]]
                "stop-reference" [["INVALID_GRADIENT_STOPS" []]]
                "plain" []}
               (issues {"one" (gradient {"stops" (subvec stops 0 1)})
                        "no-stops" [{"kind" "linear"} "gradient"]
                        "no-color" (with-stop {"position" "1"})
                        "no-position" (with-stop {"color" "#fff"})
                        "stop-reference" (with-stop "{plain}")
                        "plain" (gradient {})}))))
    (t/testing "positions go from 0 to 1, or from 0% to 100%"
      (t/is (= {"half" [] "percent" []
                "big" [["INVALID_GRADIENT_STOP_POSITION" []]]
                "big-percent" [["INVALID_GRADIENT_STOP_POSITION" []]]
                "px" [["INVALID_GRADIENT_STOP_POSITION" []]]
                "not-a-number" [["INVALID_GRADIENT_STOP_POSITION" []]]}
               (issues {"half" (with-stop {"color" "#fff" "position" "0.5"})
                        "percent" (with-stop {"color" "#fff" "position" "50%"})
                        "big" (with-stop {"color" "#fff" "position" "1.5"})
                        "big-percent" (with-stop {"color" "#fff" "position" "150%"})
                        "px" (with-stop {"color" "#fff" "position" "8px"})
                        "not-a-number" (with-stop {"color" "#fff" "position" "#fff"})}))))
    (t/testing "the angle is a rotation in any angle unit"
      (t/is (= {"deg" [] "turn" [] "rad" [] "grad" []}
               (issues {"deg" (gradient {"angle" "45deg"})
                        "turn" (gradient {"angle" "0.25turn"})
                        "rad" (gradient {"angle" "1rad"})
                        "grad" (gradient {"angle" "100grad"})}))))
    (t/testing "the angle takes no length, percentage or time"
      (t/is (= {"px" [["INVALID_ROTATION_UNIT" ["angle"]]]
                "percent" [["INVALID_ROTATION_UNIT" ["angle"]]]
                "time" [["INVALID_ROTATION_UNIT" ["angle"]]]}
               (issues {"px" (gradient {"angle" "12px"})
                        "percent" (gradient {"angle" "50%"})
                        "time" (gradient {"angle" "1s"})}))))
    (t/testing "the angle and the stop colors fail with the codes of their types"
      (t/is (= {"bad-angle" [["INVALID_ROTATION_TYPE" ["angle"]]]
                "bad-color" [["INVALID_COLOR_TYPE" ["stops" 2 "color"]]]}
               (issues {"bad-angle" (gradient {"angle" "#fff"})
                        "bad-color" (with-stop {"color" "8" "position" "1"})}))))))

(t/deftest untyped-test
  (t/is (= {"untyped" [] "unknown" []}
           (codes {"untyped" ["1foo" nil] "unknown" ["1foo" "wat"]}))))

(t/deftest cached-results-test
  (let [cfg (tsc/default-config)
        lenient (update cfg :tokens token-types/register-validation "opacity" "return true;")
        errors (fn [cfg v] (mapv :error (validation/validate cfg "opacity" (sym/number v))))]
    (t/is (= ["INVALID_OPACITY_RANGE"] (errors cfg 2)))
    (t/is (= ["INVALID_OPACITY_RANGE"] (errors cfg 2)) "from the cache")
    (t/testing "a new validation script is not answered from the old cache"
      (t/is (= [nil] (errors lenient 2)))
      (t/is (= ["INVALID_OPACITY_RANGE"] (errors cfg 2))))))

(t/deftest script-failures-test
  (let [with-script (fn [script] (update (tsc/default-config) :tokens token-types/register-validation "opacity" script))
        result (fn [cfg] (-> (validation/validate cfg "opacity" (sym/number 2)) first (select-keys [:error :data])))
        unparsable (with-script "return (;")
        raising (with-script "return {input} / 0;")
        not-a-code (with-script "return 5;")]
    (t/is (= {:error "VALIDATION_INVALID_SCRIPT" :data {:script "return (;"}} (result unparsable)))
    (t/is (= {:error "VALIDATION_INVALID_RESULT"} (result not-a-code)))
    (t/testing "a raising script keeps its error as the cause"
      (t/is (= "VALIDATION_ERROR" (:error (result raising))))
      (t/is (= :operations/division-by-zero (get-in (result raising) [:data :cause :code])))
      (t/is (= (result raising) (result raising)) "the cached result keeps the data"))
    (t/testing "issues carry the data and no message"
      (let [issue (get-in (tsc/build {"x" {:value "2" :type "opacity"}} {:config unparsable}) [:issues "x" 0])]
        (t/is (= {:type :tokenscript/issue :code "VALIDATION_INVALID_SCRIPT" :severity :warning
                  :token-name "x" :path nil :data {:script "return (;" :token-type "opacity"}}
                 issue))))))

(t/deftest error-types-test
  (t/is (= ["INVALID_NUMBER_UNIT" "INVALID_NUMBER_TYPE"]
           (token-types/validation-error-types (:tokens (tsc/default-config)) "number")))
  (t/is (= ["INVALID_SIZING_UNIT" "INVALID_SIZING_NEGATIVE" "INVALID_SIZING_TYPE"]
           (token-types/validation-error-types (:tokens (tsc/default-config)) "sizing"))))
