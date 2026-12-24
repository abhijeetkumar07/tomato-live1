package com.tomato.live.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tomato.live.common.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** Gemini through its OpenAI-compatible chat completions endpoint, with function calling. */
@Component
public class GeminiClient implements LlmClient {
    private static final Logger log = LoggerFactory.getLogger(GeminiClient.class);
    private static final int MAX_ROUNDS = 4;

    private final ObjectMapper mapper;
    private final String apiKey;
    private final String model;
    private final RestClient http;

    public GeminiClient(ObjectMapper mapper, AppProperties props) {
        this.mapper = mapper;
        this.apiKey = props.support().geminiApiKey();
        this.model = props.support().geminiModel();
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(5000);
        f.setReadTimeout(15000);
        this.http = RestClient.builder().baseUrl(props.support().geminiBaseUrl()).requestFactory(f).build();
    }

    @Override
    public boolean available() {
        return apiKey != null && !apiKey.isBlank();
    }

    @Override
    public Result chat(String system, String user, List<Tool> tools, Function<ToolCall, Object> executor) {
        ArrayNode messages = mapper.createArrayNode();
        messages.addObject().put("role", "system").put("content", system);
        messages.addObject().put("role", "user").put("content", user);

        ArrayNode toolDefs = mapper.createArrayNode();
        for (Tool t : tools) {
            ObjectNode fn = toolDefs.addObject().put("type", "function").putObject("function");
            fn.put("name", t.name()).put("description", t.description());
            fn.set("parameters", mapper.valueToTree(t.parameters()));
        }

        List<ToolCall> made = new ArrayList<>();
        for (int round = 0; round < MAX_ROUNDS; round++) {
            ObjectNode req = mapper.createObjectNode();
            req.put("model", model);
            req.set("messages", messages);
            req.set("tools", toolDefs);
            req.put("temperature", 0.1);

            JsonNode res = http.post().uri("/chat/completions")
                    .header("Authorization", "Bearer " + apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(req.toString())
                    .retrieve()
                    .body(JsonNode.class);
            JsonNode msg = res == null ? null : res.path("choices").path(0).path("message");
            if (msg == null || msg.isMissingNode()) break;

            JsonNode calls = msg.path("tool_calls");
            if (calls.isArray() && !calls.isEmpty()) {
                ObjectNode assistant = messages.addObject();
                assistant.put("role", "assistant");
                assistant.set("tool_calls", calls);
                for (JsonNode c : calls) {
                    String name = c.path("function").path("name").asText();
                    JsonNode args;
                    try { args = mapper.readTree(c.path("function").path("arguments").asText("{}")); }
                    catch (Exception e) { args = mapper.createObjectNode(); }
                    ToolCall call = new ToolCall(name, args);
                    made.add(call);
                    Object out;
                    try { out = executor.apply(call); }
                    catch (Exception e) { out = java.util.Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()); }
                    ObjectNode toolMsg = messages.addObject();
                    toolMsg.put("role", "tool");
                    if (c.hasNonNull("id")) toolMsg.put("tool_call_id", c.get("id").asText());
                    toolMsg.put("name", name);
                    toolMsg.put("content", mapper.valueToTree(out).toString());
                }
                continue;
            }
            String text = msg.path("content").asText(null);
            return new Result(text, made);
        }
        log.info("LLM finished without a final answer after {} rounds", MAX_ROUNDS);
        return new Result(null, made);
    }
}
