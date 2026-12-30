package com.karga.android.ui.karga.chat

import com.karga.android.R
import com.karga.android.domain.ToolMeta
import com.karga.android.ui.chat.ToolCall

/**
 * How one tool call looks in the chat: its glyph, what the row says while it runs and when it is done, and whether its
 * target is something typed (a command, a path: mono) or something said (a query, a question: plain).
 */
internal data class KargaToolLook(val icon: Int, val running: String, val done: String, val mono: Boolean = false)

/** What a row says of a tool that has no words of its own here or in Desktop's table. */
private fun plain(icon: Int, name: String): KargaToolLook {
    val words = ToolMeta.titleForTool(name)
    return KargaToolLook(icon, running = "Using ${words.lowercase()}", done = "Used ${words.lowercase()}")
}

private val LOOKS: Map<String, KargaToolLook> = buildMap {
    fun tool(name: String, icon: Int, running: String, done: String, mono: Boolean = false) = put(name, KargaToolLook(icon, running, done, mono))
    // the shell and its processes
    tool("terminal", R.drawable.karga_tool_terminal, "Running a command", "Ran a command", mono = true)
    tool("read_terminal", R.drawable.karga_tool_terminal, "Reading the terminal", "Read the terminal", mono = true)
    tool("close_terminal", R.drawable.karga_tool_terminal, "Closing the terminal", "Closed the terminal", mono = true)
    tool("execute_code", R.drawable.karga_tool_code, "Running code", "Ran code", mono = true)
    tool("process_manage", R.drawable.karga_tool_process, "Checking a process", "Checked a process", mono = true)
    // files
    tool("read_file", R.drawable.karga_tool_read, "Reading a file", "Read a file", mono = true)
    tool("write_file", R.drawable.karga_tool_edit, "Writing a file", "Wrote a file", mono = true)
    tool("edit_file", R.drawable.karga_tool_edit, "Editing a file", "Edited a file", mono = true)
    tool("patch", R.drawable.karga_tool_edit, "Editing a file", "Edited a file", mono = true)
    tool("list_files", R.drawable.karga_tool_folder, "Listing files", "Listed files", mono = true)
    tool("search_files", R.drawable.karga_tool_find, "Searching files", "Searched files", mono = true)
    // the web
    tool("web_search", R.drawable.karga_tool_search, "Searching the web", "Searched the web")
    tool("web_extract", R.drawable.karga_tool_web, "Reading a page", "Read a page")
    tool("browser_navigate", R.drawable.karga_tool_browser, "Opening a page", "Opened a page")
    tool("browser_exec", R.drawable.karga_tool_browser, "Using the browser", "Used the browser")
    // pictures and sound
    tool("vision_analyze", R.drawable.karga_tool_look, "Looking at an image", "Looked at an image")
    tool("video_analyze", R.drawable.karga_tool_look, "Watching a video", "Watched a video")
    tool("image_generate", R.drawable.karga_tool_image, "Making an image", "Made an image")
    tool("video_generate", R.drawable.karga_tool_video, "Making a video", "Made a video")
    tool("text_to_speech", R.drawable.karga_tool_voice, "Recording a voice reply", "Recorded a voice reply")
    // what the bot knows and plans
    tool("memory", R.drawable.karga_tool_memory, "Saving to memory", "Saved to memory")
    tool("hindsight_recall", R.drawable.karga_tool_memory, "Recalling", "Recalled")
    tool("session_search", R.drawable.karga_tool_find, "Searching past chats", "Searched past chats")
    tool("session_search_recall", R.drawable.karga_tool_find, "Searching past chats", "Searched past chats")
    tool("skill_view", R.drawable.karga_tool_skill, "Reading a skill", "Read a skill")
    tool("skills_list", R.drawable.karga_tool_skill, "Looking through skills", "Looked through skills")
    tool("skill_manage", R.drawable.karga_tool_skill, "Updating a skill", "Updated a skill")
    tool("todo", R.drawable.karga_tool_todo, "Updating the plan", "Updated the plan")
    tool("todo_list", R.drawable.karga_tool_todo, "Updating the plan", "Updated the plan")
    tool("cronjob", R.drawable.karga_tool_schedule, "Setting up an automation", "Set up an automation")
    tool("cronjob_manage", R.drawable.karga_tool_schedule, "Setting up an automation", "Set up an automation")
    tool("clarify", R.drawable.karga_tool_ask, "Asking you", "Asked you")
    tool("delegate_task", R.drawable.karga_tool_delegate, "Handing off a task", "Handed off a task")
    tool("computer_use", R.drawable.karga_tool_pointer, "Using the computer", "Used the computer")
    tool("manage_connections", R.drawable.karga_tool_connect, "Checking connections", "Checked connections")
}

/** The look of the tool [name] is; a name this app has never heard of keeps its family's glyph where it has one. */
internal fun toolLookOf(name: String): KargaToolLook = LOOKS[name] ?: when {
    name.startsWith("browser_") -> plain(R.drawable.karga_tool_browser, name)
    name.startsWith("web_") -> plain(R.drawable.karga_tool_web, name)
    name.startsWith("mcp_") -> plain(R.drawable.karga_tool_connect, name.removePrefix("mcp_"))
    name.contains("terminal") || name.contains("shell") || name.contains("bash") -> LOOKS.getValue("terminal")
    name.startsWith("hindsight_") || name.contains("memory") -> plain(R.drawable.karga_tool_memory, name)
    name.contains("image") || name.contains("vision") -> plain(R.drawable.karga_tool_image, name)
    else -> plain(R.drawable.karga_tool_other, name)
}

/** The row of [call]: a call with no tool name (the demo's, an old fixture's) keeps the title it was given. */
internal fun toolLookOf(call: ToolCall): KargaToolLook {
    if (call.name.isNotEmpty()) return toolLookOf(call.name)
    val terminal = call.kind == ToolCall.Kind.Terminal
    return KargaToolLook(if (terminal) R.drawable.karga_tool_terminal else R.drawable.karga_tool_read, call.title, call.title, mono = true)
}
