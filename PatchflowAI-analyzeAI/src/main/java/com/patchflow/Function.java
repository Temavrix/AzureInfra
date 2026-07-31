package com.patchflow;

import com.microsoft.azure.functions.*;
import com.microsoft.azure.functions.annotation.*;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.*;
import com.google.gson.JsonArray;

public class Function {


    @FunctionName("analyzeAI")
    public HttpResponseMessage run(

        @HttpTrigger(
            name = "request",
            methods = {HttpMethod.POST},
            authLevel = AuthorizationLevel.FUNCTION
        )
        HttpRequestMessage<String> request,
        final ExecutionContext context

    ) {
        try {

            String body = request.getBody();

            if (body == null || body.isBlank()) {
                return request.createResponseBuilder(HttpStatus.BAD_REQUEST)
                    .body("Request body is empty")
                    .build();
            }

            JsonObject requestJson = JsonParser.parseString(body).getAsJsonObject();

            if (!requestJson.has("prompt")) {
                return request.createResponseBuilder(HttpStatus.BAD_REQUEST)
                    .body("Missing prompt field")
                    .build();
            }

            if (!requestJson.has("prompt") || requestJson.get("prompt").isJsonNull()) {

                return request.createResponseBuilder(HttpStatus.BAD_REQUEST)
                    .body("Missing prompt field")
                    .build();
            }

            String prompt = requestJson.get("prompt").getAsString();

            String apiKey = System.getenv( "OPENROUTER_API_KEY");

            if(apiKey == null){return request.createResponseBuilder(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body("OPENROUTER_API_KEY missing")
                    .build();
            }

            // Create HTTP client for sending requests to the AI API
            HttpClient client = HttpClient.newHttpClient();

            String[] models = {
                "google/gemma-4-31b-it:free",
                "meta-llama/llama-3.3-70b-instruct:free",
                "mistralai/mistral-small-3.2-24b-instruct:free",
                "cohere/north-mini-code:free",
                "nvidia/nemotron-3-ultra-550b-a55b:free"
            };

            String aiResponse = null;

            for (String model : models) {

                JsonObject payload = new JsonObject();
                payload.addProperty("model", model);
                payload.addProperty("max_tokens", 500);
                payload.addProperty("temperature", 0.5);

                JsonObject message = new JsonObject();
                message.addProperty("role", "user");
                message.addProperty("content", prompt);

                JsonArray messages = new JsonArray();
                messages.add(message);

                payload.add("messages", messages);

                HttpRequest aiRequest = HttpRequest.newBuilder()
                    .uri(URI.create("https://openrouter.ai/api/v1/chat/completions"))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .header("HTTP-Referer", "http://localhost")
                    .header("X-Title", "PatchFlow")
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .build();

                HttpResponse<String> response =
                    client.send(aiRequest, HttpResponse.BodyHandlers.ofString());

                if (response.statusCode() == 429) {
                    continue;
                }

                if (response.statusCode() >= 400) {
                    continue;
                }
                    
                JsonObject jsonResponse;
                try {
                    jsonResponse = JsonParser.parseString(response.body()).getAsJsonObject();
                } catch (Exception ex) {
                    context.getLogger().warning("Invalid JSON returned by model: " + model);
                    continue;
                }
                
                if (jsonResponse.has("choices")) {
                    aiResponse = jsonResponse
                        .getAsJsonArray("choices")
                        .get(0)
                        .getAsJsonObject()
                        .getAsJsonObject("message")
                        .get("content")
                        .getAsString();
                    break;
                }


                if (jsonResponse.has("error")) {
                    JsonObject error = jsonResponse.getAsJsonObject("error");
                    context.getLogger().warning("Model failed: " + model + " Error: " + error.toString());

                    if (error.has("code")
                        && error.get("code").getAsInt() == 429) {
                        continue; // Try next model
                    }

                    return request.createResponseBuilder(HttpStatus.BAD_REQUEST)
                        .body(error.toString())
                        .build();
                }
            }

            if (aiResponse == null) {
                    return request.createResponseBuilder(HttpStatus.TOO_MANY_REQUESTS)
                        .body("All AI models are currently unavailable.")
                        .build();
                }

            return request.createResponseBuilder(HttpStatus.OK).body(aiResponse).build();
        }
        catch(Exception e){
            e.printStackTrace();
            context.getLogger().severe(e.getMessage());

            return request.createResponseBuilder(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(e.getMessage())
                .build();

        }
    }
}