package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N11.2 (3.19) — the grey run-summary line, against Desktop `run-summary.ts`
 * semantics: clause order, noun/verb tables, count forms, comma-join with
 * only the first clause capitalized, failed tail.
 */
class ToolRunSummaryTest {
    private fun tool(
        name: String,
        done: Boolean = true,
        error: Boolean = false,
        durationS: Double? = null,
        argPath: String? = null,
        argUrls: List<String> = emptyList(),
        searchQuery: String? = null,
    ) = ToolCall(
        id = "t-$name",
        name = name,
        emoji = "",
        title = "",
        command = "",
        done = done,
        status =
            when {
                error -> ToolStatus.ERROR
                done -> ToolStatus.SUCCESS
                else -> ToolStatus.RUNNING
            },
        durationS = durationS,
        argPath = argPath,
        argUrls = argUrls,
        searchQuery = searchQuery,
    )

    @Test
    fun `a settled run reads as past-tense clauses in desktop order`() {
        val line =
            ToolRunSummary.summarize(
                listOf(
                    tool("terminal", durationS = 3.0),
                    tool("terminal", durationS = 2.0),
                    tool("read_file", argPath = "sidecar/src/proxy.rs"),
                    tool("web_extract", argUrls = listOf("https://example.com/a")),
                    tool("web_search", searchQuery = "fcm android"),
                ),
                live = false,
            )
        // D12-C frame literal (79:4892): RUN precedes EDIT — the one
        // deliberate divergence from Desktop's CATEGORY_ORDER
        assertEquals("Ran 2 commands, explored proxy.rs, searched “fcm android”, read example.com", line)
    }

    @Test
    fun `file edits stay out of the run but ride the group summary 79-4886`() {
        val tools = listOf(tool("patch", argPath = "docs/PLAN.md"), tool("terminal"), tool("terminal"))
        assertEquals(listOf("terminal", "terminal"), ToolRunSummary.runItems(tools).map { it.name })
        // the group card stands for the whole turn — edits in the summary
        val line = ToolRunSummary.summarize(tools, live = false)
        assertEquals("Ran 2 commands, edited PLAN.md", line)
    }

    @Test
    fun `a live run speaks in the present tense from the pending call`() {
        val tools = listOf(tool("terminal"), tool("terminal"), tool("read_file", argPath = "a.rs", done = false))
        val line = ToolRunSummary.summarize(tools, live = true)
        assertEquals("Ran 2 commands, exploring a.rs", line)
    }

    @Test
    fun `failed calls append the desktop locale clause`() {
        val tools = listOf(tool("terminal", error = true), tool("terminal"))
        assertEquals("Ran 2 commands, 1 tool call failed", ToolRunSummary.summarize(tools, live = false))
    }

    @Test
    fun `web extract counts urls not calls`() {
        val tools = listOf(tool("web_extract", argUrls = listOf("https://a.com/1", "https://b.com/2", "https://c.com/3")))
        assertEquals("Read 3 pages", ToolRunSummary.summarize(tools, live = false))
    }

    @Test
    fun `unknown and browser-prefixed tools find their categories`() {
        assertEquals(
            "Performed 2 browser actions, used 1 tool",
            ToolRunSummary.summarize(listOf(tool("browser_click"), tool("browser_fill"), tool("mcp_fancy")), live = false),
        )
    }

    @Test
    fun `total seconds sums the whole turn - edits counted 79-4886`() {
        val tools =
            listOf(tool("terminal", durationS = 3.0), tool("patch", argPath = "a", durationS = 10.0), tool("web_extract", durationS = 1.0))
        assertEquals(14.0, ToolRunSummary.totalSeconds(tools), 0.0001)
    }

    @Test
    fun `silent tools never join the run`() {
        assertTrue(ToolRunSummary.isSilentTool("todo"))
        assertEquals(0, ToolRunSummary.runItems(listOf(tool("todo"))).size)
    }
}
