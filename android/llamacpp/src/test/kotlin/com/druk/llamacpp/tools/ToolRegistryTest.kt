package com.druk.llamacpp.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ToolRegistryTest {
    private class StubTool(override val name: String) : Tool {
        override val description = "test tool"
        override val parametersSchema = "{\"type\":\"object\"}"
        override fun execute(arguments: String) = "{}"
    }

    @Test
    fun replaceToolsWithPrefixRefreshesDynamicToolsOnly() {
        val registry = ToolRegistry()
        registry.register(StubTool("web_search"))
        registry.register(StubTool("mcp_old_tool"))
        registry.setToolEnabled("mcp_old_tool", true)

        registry.replaceToolsWithPrefix("mcp_", listOf(StubTool("mcp_new_tool")))

        assertNotNull(registry.getTool("web_search"))
        assertNull(registry.getTool("mcp_old_tool"))
        assertNotNull(registry.getTool("mcp_new_tool"))
        assertFalse(registry.isToolEnabled("mcp_new_tool"))
        assertEquals(2, registry.getAllTools().size)
    }
}
