package com.nageoffer.shortlink.aigateway.support;

import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionMessage;
import com.nageoffer.shortlink.aigateway.dto.req.AiChatCompletionReqDTO;

import java.util.ArrayList;
import java.util.List;

/**
 * 聊天补全请求的测试夹具。
 * <p>
 * 由来：原先 11 个测试类里各自写了一份构造请求的私有方法，拆开看只有三个可变项
 * （model / content / stream），其余样板完全一样。
 * 样板每个类抄一遍的代价不在字符数，而在于：DTO 加一个必填字段时，
 * 要记得改 11 处，忘一处就是一条只在那个测试里才复现的怪 bug。
 * <p>
 * <b>默认值刻意选成"能跑通最常见那条路径"</b>：model 用 gpt-4o-mini，一条 user 消息，
 * 非流式。测试里凡是要验证别的东西，就不该被"连请求都没构造对"绊住。
 */
public final class ChatRequestFixtures {

    public static final String DEFAULT_MODEL = "gpt-4o-mini";

    public static final String DEFAULT_CONTENT = "hello";

    private ChatRequestFixtures() {
    }

    /**
     * 最常见的那条：默认模型、单条 user 消息、非流式。
     */
    public static AiChatCompletionReqDTO simpleRequest() {
        return builder().build();
    }

    /**
     * 指定模型，其余同 {@link #simpleRequest()}。
     */
    public static AiChatCompletionReqDTO requestForModel(String model) {
        return builder().model(model).build();
    }

    /**
     * 非流式、指定内容的单条消息请求。
     */
    public static AiChatCompletionReqDTO requestWithContent(String content) {
        return builder().content(content).build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 流式开关在真实调用里影响整条链路（缓冲、结算时机、SSE 封装），
     * 所以做成显式方法而不是一个 boolean 参数——读调用点时能看出在测哪条路径。
     */
    public static AiChatCompletionReqDTO streamingRequest() {
        return builder().stream(true).build();
    }

    public static final class Builder {

        private String model = DEFAULT_MODEL;

        private String content = DEFAULT_CONTENT;

        private String role = "user";

        private boolean stream = false;

        private final List<AiChatCompletionMessage> extraMessages = new ArrayList<>();

        private Double temperature;

        private Integer maxTokens;

        public Builder model(String model) {
            this.model = model;
            return this;
        }

        public Builder content(String content) {
            this.content = content;
            return this;
        }

        public Builder role(String role) {
            this.role = role;
            return this;
        }

        public Builder stream(boolean stream) {
            this.stream = stream;
            return this;
        }

        public Builder temperature(Double temperature) {
            this.temperature = temperature;
            return this;
        }

        public Builder maxTokens(Integer maxTokens) {
            this.maxTokens = maxTokens;
            return this;
        }

        /**
         * 追加一条消息。多轮对话的测试（历史裁剪、上下文长度）需要它，
         * 但顺序有意义，所以按调用顺序追加而不是接受一个可乱序的集合。
         */
        public Builder message(String role, String content) {
            AiChatCompletionMessage message = new AiChatCompletionMessage();
            message.setRole(role);
            message.setContent(content);
            extraMessages.add(message);
            return this;
        }

        public AiChatCompletionReqDTO build() {
            AiChatCompletionReqDTO request = new AiChatCompletionReqDTO();
            request.setModel(model);
            request.setStream(stream);
            request.setTemperature(temperature);
            request.setMaxTokens(maxTokens);

            AiChatCompletionMessage first = new AiChatCompletionMessage();
            first.setRole(role);
            first.setContent(content);

            List<AiChatCompletionMessage> messages = new ArrayList<>();
            messages.add(first);
            messages.addAll(extraMessages);
            request.setMessages(messages);
            return request;
        }
    }
}
