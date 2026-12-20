// Runs scenarios without a model: every message brings the replies a perfect model would write, and the real tools run them.
// So evaluation/scripts/scenario_run.py --check can prove that a scenario can be solved and that its checks notice it.
package io.github.tostapane.hven

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Reads one message per line and writes one record for each, with the fields of ModelRun.record that the checks use.
// The only argument, optional, is the tool routing: direct (default), grouped or gateway. The replies then include selectors.
suspend fun main(args: Array<String>) {
    val catalog = Tool.load(resource("tools.json"))
    val routing = ToolRouting.valueOf((args.firstOrNull() ?: "direct").uppercase())
    // The scripted model counts characters, so it needs much more room than tokens would.
    val agent = Agent(Qwen35, catalog, Limits(context = 10_000_000, stepTokens = 100_000, messageTokens = 1_000_000), routing)
    var phone: SimulatedPhone? = null
    var tools: Tools? = null
    for (line in System.`in`.bufferedReader().lineSequence()) {
        val turn = Json.parseToJsonElement(line).jsonObject
        if (turn.flag("new_chat")) {
            agent.forget()
            tools = null
        }
        if (!turn.flag("keep_test_data")) phone = null
        val simulated = phone ?: SimulatedPhone(turn, ModelConfig::now).also { phone = it }
        simulated.begin(turn)
        val chat = tools ?: Tools(simulated.phone, turn.flag("temporary"), simulated.canPick, simulated::answer).also { tools = it }
        val message = turn.getValue("message").jsonPrimitive.content
        val shared = sharedText(null, turn.find("shared"))
        chat.beginTurn(message, shared != null, simulated.now())
        // Once the script is over, an empty reply ends the message.
        val replies = turn.getValue("replies").jsonArray.map { it.jsonPrimitive.content } + List(20) { "" }
        val traces = mutableListOf<Trace>()
        val report = agent.run(Script(*replies.toTypedArray()), shared?.attachedTo(message) ?: message, simulated.now(), { false }, {}) {
            chat.run(it, Trace().also(traces::add))
        }
        val ran = traces.iterator()
        val selections = report.routing.map { it.write }.toSet()
        val written = replies.take(report.attempts.size + report.routing.size + 1)
        out.println(JsonObject(simulated.record() + mapOf(
            "id" to turn.getValue("id"),
            "message" to JsonPrimitive(message),
            "outputs" to JsonArray(written.filterIndexed { i, _ -> i !in selections }.map(::JsonPrimitive)),
            "routing" to JsonArray(report.routing.map { it.record(replies[it.write], null) }),
            "results" to JsonArray(report.attempts.map { JsonPrimitive(it.result.line) }),
            "tool_calls" to JsonArray(report.attempts.map { it.record(if (it.ran) ran.next() else Trace()) }),
            "stop_reason" to JsonPrimitive(report.stop),
            "final_answer" to JsonPrimitive(report.answer),
        )))
    }
}
