package com.minilambda.invocation;

import com.fasterxml.jackson.databind.JsonNode;

/** The JSON that runtime/agent.py answers with. */
record AgentResponse(JsonNode result, String logs, String error) {
}
