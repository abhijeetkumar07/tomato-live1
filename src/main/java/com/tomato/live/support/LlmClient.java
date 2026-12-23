package com.tomato.live.support;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** A chat model that can call tools. Implementations must never be the source of order facts. */
public interface LlmClient {

    record Tool(String name, String description, Map<String, Object> parameters) {}

    record ToolCall(String name, JsonNode args) {}

    record Result(String text, List<ToolCall> calls) {}

    boolean available();

    /**
     * Runs the tool loop: the model asks for tools, {@code executor} runs them against real data,
     * results go back, until the model answers or the round limit is hit.
     */
    Result chat(String system, String user, List<Tool> tools, Function<ToolCall, Object> executor);
}
