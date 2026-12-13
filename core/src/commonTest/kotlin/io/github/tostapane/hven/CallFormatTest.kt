// Checks how tool calls are read in the three formats. The same tests run on a laptop's JVM and natively (-Pportability).
package io.github.tostapane.hven

import kotlin.test.Test
import kotlin.test.assertEquals

class CallFormatTest {
    // Calls use the same typed arguments across models. Partial calls cannot dispatch.
    @Test
    fun typedCalls() {
        val catalog = Tool.load("""[{"name":"test","parameters":{"properties":{
            "ids":{"type":"array","items":{"type":"integer"}},"on":{"type":"boolean"},"x":{"type":"number"}
        },"required":["ids","on","x"]},"hven":{"kind":"action"}}]""")
        val examples = mapOf(
            CallFormat.QWEN to "<tool_call>\n<function=test>\n<parameter=ids>\n[2, 3]\n</parameter>\n" +
                "<parameter=on>\ntrue\n</parameter>\n<parameter=x>\n-1.5\n</parameter>\n</function>\n</tool_call>",
            CallFormat.LFM to "<|tool_call_start|>[test(ids=[2, 3], on=true, x=-1.5)]<|tool_call_end|>",
            CallFormat.GEMMA to "<|tool_call>call:test{ids:[2,3],on:true,x:-1.5}<tool_call|>",
        )
        for ((format, text) in examples) {
            assertEquals("""{"ids":[2,3],"on":true,"x":-1.5}""", format.parse(text, catalog)!!.args.toString())
            assertEquals(null, format.parse(text.dropLast(1), catalog))
            assertEquals(null, format.parse(text, emptyList()))
        }
    }

    // Text before a call can span lines. Quoted punctuation stays, a choice must be one of the options, and only an
    // argument marked for it can be empty.
    @Test
    fun textArguments() {
        val catalog = Tool.load("""[{"name":"save","parameters":{"properties":{
            "text":{"type":"string"},"place":{"type":"string"},"app":{"type":"string","enum":["sms","email"]}
        },"required":["text"]},"hven":{"kind":"action","allowEmpty":["place"]}}]""")
        fun calls(text: String, place: String, app: String) = mapOf(
            CallFormat.QWEN to "<tool_call>\n<function=save>\n<parameter=text>\n$text\n</parameter>\n<parameter=place>\n$place\n</parameter>\n" +
                "<parameter=app>\n$app\n</parameter>\n</function>\n</tool_call>",
            CallFormat.LFM to "<|tool_call_start|>[save(text=\"$text\", place='$place', app='$app')]<|tool_call_end|>",
            CallFormat.GEMMA to "<|tool_call>call:save{text:<|\"|>$text<|\"|>,place:<|\"|>$place<|\"|>,app:<|\"|>$app<|\"|>}<tool_call|>",
        )
        for ((format, call) in calls("Café, I'm late: 10:30!", "", "sms")) {
            val args = format.parse("First line.\nSecond line.\n$call\n", catalog)!!.args
            assertEquals(listOf("Café, I'm late: 10:30!", "", "sms"), listOf("text", "place", "app").map(args::text))
        }
        for ((format, call) in calls("", "Rome", "sms").toList() + calls("Hi", "Rome", "fax").toList()) assertEquals(null, format.parse(call, catalog))
    }
}
