package com.minilambda.invocation;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The JSON that runtime/agent.py answers with.
 *
 * @param loaded false if the user's code could not be imported
 */
record AgentResponse(JsonNode result, String logs, String error, boolean loaded) {
}
