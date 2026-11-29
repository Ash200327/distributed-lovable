package com.codingshuttle.distributed_lovable.intelligence_service.llm;

import com.codingshuttle.distributed_lovable.common_lib.dto.FileNode;
import com.codingshuttle.distributed_lovable.intelligence_service.client.WorkspaceClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class FileTreeContextAdvisor implements StreamAdvisor {

    private final WorkspaceClient workspaceClient;

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain streamAdvisorChain) {
        Map<String, Object> context = request.context();
        Long projectId = Long.parseLong(context.getOrDefault("projectId", 0).toString());

        ChatClientRequest augmentedChatClientRequest = augmentRequestWithFileTree(request, projectId);

        return streamAdvisorChain.nextStream(augmentedChatClientRequest);
    }

    private ChatClientRequest augmentRequestWithFileTree(ChatClientRequest request, Long projectId) {

        List<Message> incomingMessages = request.prompt().getInstructions();

        Message systemMessage = incomingMessages.stream()
                .filter(m -> m.getMessageType() == MessageType.SYSTEM)
                .findFirst()
                .orElse(null);

        List<Message> userMessages = incomingMessages.stream()
                .filter(m -> m.getMessageType() != MessageType.SYSTEM)
                .toList();

        List<Message> allMessages = new ArrayList<>();

        // Add original system message
        if (systemMessage != null) {
            allMessages.add(systemMessage);
        }

        List<FileNode> fileTree = workspaceClient.getFileTree(projectId).files();
        StringBuilder contextBuilder = new StringBuilder();
        contextBuilder.append("\n\n---- FILE_TREE ----\n").append(fileTree.toString());

        // Preload key entry & source files so the model can immediately generate <file> edits reliably
        List<String> priorityPaths = List.of(
                "package.json",
                "index.html",
                "src/App.tsx",
                "src/pages/Index.tsx",
                "src/index.css"
        );
        List<String> pathsToPreload = new ArrayList<>();
        for (String p : priorityPaths) {
            if (fileTree.stream().anyMatch(f -> p.equals(f.path()))) {
                pathsToPreload.add(p);
            }
        }
        // Also include up to 4 other small src/ ts/tsx/css files if present
        for (FileNode node : fileTree) {
            String p = node.path();
            if (pathsToPreload.size() >= 9) break;
            if (!pathsToPreload.contains(p) && p.startsWith("src/")
                    && (p.endsWith(".tsx") || p.endsWith(".ts") || p.endsWith(".css"))) {
                pathsToPreload.add(p);
            }
        }

        if (!pathsToPreload.isEmpty()) {
            contextBuilder.append("\n\n---- CURRENT_FILE_CONTENTS ----\n");
            int totalChars = 0;
            for (String path : pathsToPreload) {
                if (totalChars > 16000) break;
                try {
                    String content = workspaceClient.getFileContent(projectId, path);
                    if (content != null) {
                        contextBuilder.append("--- START OF FILE: ").append(path).append(" ---\n")
                                .append(content).append("\n--- END OF FILE ---\n");
                        totalChars += content.length();
                    }
                } catch (Exception e) {
                    log.debug("Skipped preloading {}: {}", path, e.getMessage());
                }
            }
        }

        allMessages.add(new SystemMessage(contextBuilder.toString()));

        allMessages.addAll(userMessages);

        return request
                .mutate()
                .prompt(new Prompt(allMessages, request.prompt().getOptions()))
                .build();
    }


    @Override
    public String getName() {
        return "FileTreeContextAdvisor";
    }

    @Override
    public int getOrder() {
        return 0;
    }
}








