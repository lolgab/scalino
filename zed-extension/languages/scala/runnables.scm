; Run and Debug buttons in the gutter, for the tasks in tasks.json (`scalino run`,
; `scalino test`) and the debugger (src/lib.rs turns those tasks into debug
; scenarios). Captures without a leading `_` reach the tasks as
; $ZED_CUSTOM_<name>; scalino finds `app.Main` from `--main-class Main`.

; @main def hello()
(function_definition
  (annotation
    name: (type_identifier) @_annotation
    (#eq? @_annotation "main"))
  name: (identifier) @run @scala_main
  (#set! tag scala-main))

; object Main: def main(args: Array[String])
(object_definition
  name: (identifier) @run @scala_main
  body: (template_body
    (function_definition
      name: (identifier) @_method
      (#eq? @_method "main")))
  (#set! tag scala-main))

; object Main extends App / IOApp / IOApp.Simple / ZIOAppDefault
(object_definition
  name: (identifier) @run @scala_main
  extend: (extends_clause
    type: (_) @_parent
    (#match? @_parent "^(App|IOApp|IOApp\\.Simple|cats\\.effect\\.IOApp|cats\\.effect\\.IOApp\\.Simple|ZIOAppDefault|zio\\.ZIOAppDefault)$"))
  (#set! tag scala-main))

; class MySuite extends munit.FunSuite, and the other test frameworks' suites
(class_definition
  name: (identifier) @run @scala_test
  extend: (extends_clause
    type: (_) @_parent
    (#match? @_parent "(^|\\.)(FunSuite|CatsEffectSuite|ScalaCheckSuite|DisciplineSuite|AnyFunSuite|AnyFlatSpec|AnyWordSpec|AnyFreeSpec|AnyFunSpec|AnyPropSpec)$"))
  (#set! tag scala-test))

(object_definition
  name: (identifier) @run @scala_test
  extend: (extends_clause
    type: (_) @_parent
    (#match? @_parent "(^|\\.)(TestSuite|SimpleIOSuite|IOSuite|ZIOSpecDefault)$"))
  (#set! tag scala-test))
