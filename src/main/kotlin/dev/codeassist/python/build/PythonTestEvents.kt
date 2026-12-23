package dev.codeassist.python.build

import dev.ide.build.TestReport
import org.json.JSONObject

/**
 * Turns `codeassist_test`'s output into [TestReport] records for the Tests tab. Everything that is not an event
 * (a test's prints, pytest's own report) passes through as console text.
 */
internal class PythonTestEvents(private val out: (String) -> Unit) {

    /** Whether the runner got as far as saying it was done. */
    var finished = false
        private set

    fun line(text: String) {
        val at = text.indexOf(MARK)
        val event = if (at < 0) null else runCatching { JSONObject(text.substring(at + MARK.length)) }.getOrNull()
        if (event == null) {
            out(text + "\n")
            return
        }
        // A program that printed without a line break leaves its text in front of the event.
        if (at > 0) out(text.substring(0, at) + "\n")

        val suite = event.optString("suite")
        val test = event.optString("test")
        val millis = event.optLong("millis")
        val message = event.optString("message")
        when (event.optString("event")) {
            "queued" -> out(TestReport.queued(suite, test))
            "started" -> out(TestReport.started(suite, test))
            "passed" -> out(TestReport.passed(suite, test, millis))
            "failed" -> out(TestReport.failed(suite, test, millis, message))
            "skipped" -> out(TestReport.skipped(suite, test, message))
            "suite_failed" -> out(TestReport.suiteFailed(suite, message))
            "finished" -> {
                finished = true
                out(TestReport.finished(noTests = message.isNotEmpty()))
            }
        }
    }

    companion object {
        /** Starts an event, as `codeassist_test.py` writes it. */
        const val MARK = "\u0001py-test\u0002"
    }
}
