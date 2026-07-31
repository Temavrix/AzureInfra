package com.pistory;

import com.azure.cosmos.*;
import com.azure.cosmos.models.*;
import com.microsoft.azure.functions.*;
import com.microsoft.azure.functions.annotation.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.*;
import redis.clients.jedis.JedisPooled;

import java.util.*;

public class Function {
    @FunctionName("GetProjectHistory")
    public HttpResponseMessage run(

        @HttpTrigger(name = "req", methods = {HttpMethod.POST}, authLevel = AuthorizationLevel.ANONYMOUS)
        HttpRequestMessage<Optional<String>> request,
        final ExecutionContext context) {

        JsonObject body = JsonParser.parseString(request.getBody().orElse("{}")).getAsJsonObject();
        String projectId = body.has("projectId") ? body.get("projectId").getAsString() : null;
        String projectName = body.has("projectName") ? body.get("projectName").getAsString() : "";
        String description = body.has("description") ? body.get("description").getAsString() : "";

        String redisHost = System.getenv("REDIS_HOST");
        int redisPort = Integer.parseInt(System.getenv("REDIS_PORT"));
        String redisPassword = System.getenv("REDIS_PASSWORD");

        JedisPooled redis = new JedisPooled(
            redisHost,
            redisPort,
            null,
            redisPassword
        );

        if (projectId == null || projectId.isBlank()) {
            redis.close();
            return request.createResponseBuilder(HttpStatus.BAD_REQUEST)
                    .body("Missing projectId")
                    .build();
        }

        String cacheKey = "weekly-pulse:" + projectId;
        String cachedPulse = redis.get(cacheKey);

        if (cachedPulse != null) {
            redis.close();
            return request.createResponseBuilder(HttpStatus.OK)
                    .body(cachedPulse)
                    .build();
        }

        CosmosClient client = new CosmosClientBuilder()
            .endpoint(System.getenv("COSMOS_ENDPOINT"))
            .key(System.getenv("COSMOS_KEY"))
            .gatewayMode()
            .buildClient();

        CosmosContainer container = client.getDatabase(System.getenv("COSMOS_DATABASE")).getContainer(System.getenv("COSMOS_CONTAINER"));

        String sql = "SELECT * FROM c WHERE c.projectId=@projectId ORDER BY c.changedAt";
        SqlQuerySpec query = new SqlQuerySpec(sql, List.of(new SqlParameter("@projectId", projectId)));

        List<Object> activities = new ArrayList<>();

        container.queryItems(query, new CosmosQueryRequestOptions(), Object.class).forEach(activities::add);

        StringBuilder timeline = new StringBuilder();

        for (Object activity : activities) {
             Map<?, ?> item = (Map<?, ?>) activity;
             timeline.append("""
             Time: %s
             Issue: %s
             Status: %s -> %s
             Changed By: %s
             """.formatted(item.get("changedAt"), item.get("issueTitle"), item.get("from"), item.get("to"), item.get("changedBy")));
        }

        if (activities.isEmpty()) {
            redis.close();
            return request.createResponseBuilder(HttpStatus.OK).body("No project history found.").build();
        }

        String prompt =
        """
        You are PatchFlow AI, an experienced software engineering project analyst.

        Status meanings:
        Backlog -> Work not started.
        In Progress -> Currently being worked on.
        Code Review -> Awaiting review.
        Done -> Completed.

        Analyze only the information provided.

        Project Information

        Name:
        %s

        Description:
        %s

        Activity Timeline:
        %s

        Produce an analysis using the following sections.

        ## Project Health
        Brief summary.

        ## Positive Trends
        Bullet list.

        ## Bottlenecks
        Mention issues that appear stuck or repeatedly changing status.

        Only use information present in the activity history.
        Do not invent facts.
        Keep the entire response under 300 words.
        Do not explain your reasoning.
        Only output the final report.
        """.formatted(projectName,description,timeline);

        try {

            String apiKey = System.getenv("OPENROUTER_API_KEY");

            if(apiKey == null){
                redis.close();
                return request.createResponseBuilder(HttpStatus.INTERNAL_SERVER_ERROR)
                .body("OPENROUTER_API_KEY missing")
                .build();
            }

            // Create HTTP client for sending requests to the AI API
            HttpClient clientone = HttpClient.newHttpClient();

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
                payload.addProperty("max_tokens", 1000);
                payload.addProperty("temperature", 0.7);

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

                HttpResponse<String> response = clientone.send(aiRequest, HttpResponse.BodyHandlers.ofString());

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
                        JsonObject messageone = jsonResponse
                                .getAsJsonArray("choices")
                                .get(0)
                                .getAsJsonObject()
                                .getAsJsonObject("message");

                        context.getLogger().info(messageone.toString());

                        JsonElement content = messageone.get("content");

                        if (content == null || content.isJsonNull()) {
                            continue;
                        }

                        aiResponse = content.getAsString();
                    break;
                }
            }

            if (aiResponse == null) {
                    return request.createResponseBuilder(HttpStatus.TOO_MANY_REQUESTS).body("All AI models are currently unavailable.").build();
                }
            
                redis.setex( cacheKey, 6 * 24 * 60 * 60,aiResponse);
                for (Object activity : activities) {
                    Map<?, ?> item = (Map<?, ?>) activity;
                    String id = item.get("id").toString();
                    container.deleteItem(
                        id,
                        new PartitionKey(projectId),
                        new CosmosItemRequestOptions()
                    );
                }
                client.close();
                redis.close();
                return request.createResponseBuilder(HttpStatus.OK).body(aiResponse).build();
        }

        catch(Exception e){
            context.getLogger().severe(e.toString());

            client.close();
            redis.close();
            return request.createResponseBuilder(HttpStatus.INTERNAL_SERVER_ERROR)
                .body("Internal Server Error")
                .build();
        }

    }
        
}