# Token validation

A token type schema checks the resolved value of every token of its
type. A failed check adds a warning to the token's issues; the token
keeps its value.

`default-config` validates the [bundled token types](#bundled-token-types).
Register more token type schemas to validate other types, or to replace
a bundled one.

## Bundled token types

The names are the token types of DTCG and Tokens Studio files. A token
with another type, or without one, is not validated.

| Type | Valid values | Codes |
|---|---|---|
| `dimension`, `spacing`, `letterSpacing` | A number, a [length](#units) or a percentage | `INVALID_<TYPE>_TYPE`, `INVALID_<TYPE>_UNIT` (`INVALID_DIMENSION_TYPE`, `INVALID_SPACING_UNIT`, `INVALID_LETTER_SPACING_UNIT`, ...) |
| `sizing`, `borderRadius`, `fontSizes`, `lineHeights` | Like `dimension`, not negative | `INVALID_<TYPE>_TYPE`, `INVALID_<TYPE>_UNIT`, `INVALID_<TYPE>_NEGATIVE` (`INVALID_SIZING_NEGATIVE`, `INVALID_BORDER_RADIUS_UNIT`, `INVALID_FONT_SIZE_TYPE`, `INVALID_LINE_HEIGHT_NEGATIVE`, ...) |
| `borderWidth` | A number or a length, not negative; no percentage, as in CSS | `INVALID_BORDER_WIDTH_TYPE`, `INVALID_BORDER_WIDTH_UNIT`, `INVALID_BORDER_WIDTH_NEGATIVE` |
| `rotation` | A number of degrees, or an angle (`deg`, `turn`, `rad`, `grad`) | `INVALID_ROTATION_TYPE`, `INVALID_ROTATION_UNIT` |
| `number` | A number without a unit | `INVALID_NUMBER_TYPE`, `INVALID_NUMBER_UNIT` |
| `opacity` | A number from 0 to 1, or from `0%` to `100%` | `INVALID_OPACITY_TYPE`, `INVALID_OPACITY_RANGE` |
| `color` | A color in any color space | `INVALID_COLOR_TYPE` |
| `textCase` | `none`, `uppercase`, `lowercase` or `capitalize`, in any letter case | `INVALID_TEXT_CASE_VALUE` |
| `textDecoration` | A string; which keywords are allowed is up to the caller | `INVALID_TEXT_DECORATION_TYPE` |
| `fontWeights` | A number from 1 to 1000, a name (`bold`) or words (`700 italic`) | `INVALID_FONT_WEIGHT_TYPE`, `INVALID_FONT_WEIGHT_RANGE` |
| `fontFamilies` | A name or a list of names | `INVALID_FONT_FAMILY_TYPE` |
| `typography` | A dictionary; its fields by their types (below) | `INVALID_TYPOGRAPHY_TYPE` |
| `shadow` | A list of dictionaries; their fields by their types (below) | `INVALID_SHADOW_TYPE` |
| `gradient` | A dictionary with a `kind` (`linear` or `radial`) and at least two `stops`, each a dictionary with a `color` and a `position` from 0 to 1, or from `0%` to `100%`; its `angle` and the stop colors by their types (below) | `INVALID_GRADIENT_TYPE`, `INVALID_GRADIENT_KIND`, `INVALID_GRADIENT_STOPS`, `INVALID_GRADIENT_STOP_POSITION` |

The fields of a typography are `fontFamily`, `fontSize`, `fontWeight`,
`letterSpacing`, `lineHeight`, `paragraphSpacing`, `paragraphIndent`,
`textCase` and `textDecoration`; those of a shadow `color`, `offsetX`,
`offsetY`, `blur` and `spread`; those of a gradient `angle` (a
`rotation`) and the `color` of each stop. A failing field reports the
code of its type with the field's `:path`: `INVALID_DIMENSION_TYPE` at
`[0 "blur"]`, `INVALID_COLOR_TYPE` at `["stops" 1 "color"]`.

The checks are about the kind of value, so `1foo` (the number 1 and the
word foo, an implicit list) is not a dimension. Ranges and keywords
beyond these are up to the caller: a maximum size, the font weight
names it knows, the text decorations it supports.

### Units

The length units are `px`, `em`, `rem`, `vw`, `vh`, `pt`, `in`, `cm`,
`mm` and `ch`. An angle (`deg`, `turn`, `rad`, `grad`) or a time (`s`,
`ms`) is not a length, so `4deg` is not a border radius
(`INVALID_BORDER_RADIUS_UNIT`), and a rotation in `px` is not an angle
(`INVALID_ROTATION_UNIT`). The unit
is checked first, then the sign: `-4deg` as a border radius is
`INVALID_BORDER_RADIUS_UNIT`.

Offsets, gaps, margins and letter spacing may be negative; sizes, radii,
border widths, font sizes and line heights may not. Zero is valid.

### Units a caller accepts

A caller can narrow the units of a type, and say what each one
converts to, with `config/accept-units`:

```clojure
(require '[tokenscript.core :as ts]
         '[tokenscript.config :as config])

(def cfg
  (config/accept-units (ts/default-config)
                       {"dimension"   {"px" "px" "rem" "px"}
                        "lineHeights" {"px" "px" "rem" "px" "%" "%"}}))

(:issues (ts/build {"gap" {:value "1em" :type "dimension"}} {:config cfg}))
;; => {"gap" [{:code "INVALID_UNIT" :data {:unit "em" :units ["px" "rem"] :token-type "dimension"} ...}]}

(ts/convert-number cfg (ts/literal-number "1rem") "px")
;; => 16px
```

- A number in a unit the map leaves out fails with `INVALID_UNIT`,
  with the unit and the units the type takes in `:data`. A plain
  number is up to the type's script.
- The unit is checked first, then the type's script runs as before: a
  unit the caller accepts but the type doesn't is still the type's
  error (`10%` as a `borderWidth` is `INVALID_BORDER_WIDTH_UNIT`).
- The fields of a typography, shadow or gradient are checked as their
  types, so `lineHeights` above also covers the `lineHeight` of a
  typography.
- A type left out of the map takes the units its script takes.
- The target is what the caller converts the unit to, with
  `ts/convert-number` and the conversions of the unit registry
  ([Units](schemas.md#units)). A unit kept as it is (`{"em" "em"}`) needs no unit
  schema. Another target needs a conversion path, else `accept-units`
  raises `:config/invalid-specification` with `:reason`
  `:unknown-unit` or `:no-conversion`.

## Token type schemas

```clojure
(require '[tokenscript.core :as ts]
         '[tokenscript.config :as config]
         '[tokenscript.processor :as processor])

(def cfg
  (config/register-schemas
   (ts/default-config)
   [{:uri "/api/v1/core/opacity/0/"
     :schema {:name "opacity"
              :type "token"
              :validation {:script "if ({input} < 0 || {input} > 1) [ return \"INVALID_OPACITY_RANGE\"; ]; return true;"}}}]))

(:issues (processor/build {"faded" {:value "1.5" :type "opacity"}} {:config cfg}))
;; => {"faded" [{:type :tokenscript/issue :code "INVALID_OPACITY_RANGE" :severity :warning ...}]}
```

| Key | |
|---|---|
| `name` | The token type, matched case insensitively against the `:type` of the token data. |
| `validation.script` | The validation script. |
| `schema` | The shape of structured values, for [nested validation](#nested-values). |

## Validation scripts

The script gets the resolved value as `{input}` and returns `true` when
it is valid, or an error code string. Codes follow
`INVALID_<TYPE>_<REASON>`.

Other results become codes too:

| Result | Code |
|---|---|
| anything but `true` or a string | `VALIDATION_INVALID_RESULT` |
| the script raises | `VALIDATION_ERROR`, with the error as `:cause` (or `:error`) in `:data` |
| the script does not parse | `VALIDATION_INVALID_SCRIPT`, with `:script` in `:data` |

`token-types/validation-error-types` lists the codes the scripts of a
registry can return, read from their `return "..."` statements.

## Nested values

When the value is valid, its fields are validated by their own types.
`schema` names them with `{"type": "token", "url": <token type URI>}`,
in `properties` for an object or in `items` for a list. Objects and
lists nest, as the `stops` of a gradient: a list of objects inside an
object. Field names match ignoring case, `-` and `_`, so `lineHeight`
also finds `line-height`:

```json
{
  "name": "shadow",
  "type": "token",
  "schema": {
    "type": "list",
    "items": {
      "type": "object",
      "properties": {
        "color": { "type": "token", "url": "/api/v1/core/color/0/" },
        "blur": { "type": "token", "url": "/api/v1/core/dimension/0/" }
      }
    }
  }
}
```

A failure in a field carries its `:path` (`[0 "blur"]`). A type that
reaches itself again fails with `CIRCULAR_REFERENCE`, and validation
stops at a depth of 10 with `MAX_VALIDATION_DEPTH_EXCEEDED`.

## API

| Function | |
|---|---|
| `validation/validate` | Validates a symbol as a token type. Returns `{:valid? :error :token-type :path :data}` results. |
| `validation/type-issues` | The failures as issues, as the resolver stores them; see [Errors and issues](errors.md#issues). |
| `token-types/register-validation` | Sets the validation script of a token type in a registry. |
| `config/accept-units` | Sets the units each token type takes and their targets, see [Units a caller accepts](#units-a-caller-accepts). |

`processor/resolve-value` validates its value when given `:type`.
