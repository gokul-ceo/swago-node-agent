package com.tango.nodeagent.ports;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

public interface RuntimeAdapter {

    String type();

    String baseUrl();

    void healthCheck() throws RuntimeAdapterException;

    List<RuntimeModel> listModels() throws RuntimeAdapterException;

    default List<String> listLoadedModels() {
        return List.of();
    }

    InferenceOutput infer(
            InferenceInput input,
            Consumer<String> chunkConsumer,
            CancellationToken cancelToken
    ) throws RuntimeAdapterException, InterruptedException;

    record RuntimeModel(String runtimeRef, Long sizeBytes) {}

    record ChatMessage(String role, String content) {}

    record InferenceInput(
            String requestId,
            String runtimeRef,
            List<ChatMessage> messages,
            String prompt,
            boolean stream,
            Integer maxTokens,
            Double temperature,
            Map<String, Object> parameters
    ) {}

    record InferenceOutput(
            String content,
            Integer promptTokens,
            Integer completionTokens,
            String finishReason
    ) {}

    interface CancellationToken {
        boolean isCancelled();

        void onCancel(Runnable callback);

        CancellationToken NONE = new CancellationToken() {
            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public void onCancel(Runnable callback) {
            }
        };
    }

    class RuntimeAdapterException extends Exception {
        public RuntimeAdapterException(String message) {
            super(message);
        }

        public RuntimeAdapterException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
