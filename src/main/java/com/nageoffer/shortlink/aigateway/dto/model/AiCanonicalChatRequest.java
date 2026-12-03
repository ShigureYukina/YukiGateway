package com.nageoffer.shortlink.aigateway.dto.model;

import lombok.Builder;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 网关规范化聊天请求。
 * <p>
 * 适配器只依赖这一层：{@code messages} 已归一为强类型的 {@link AiCanonicalMessage}，
 * {@code extra} 承载请求级未显式建模的透传字段。
 * <p>
 * 消息级未建模字段由 {@link AiCanonicalMessage#getRaw()} 承接，
 * 经 {@link AiCanonicalMessage#toMap()} 展开时补齐——强类型化不吞字段。
 */
@Data
@Builder
public class AiCanonicalChatRequest {

    private String provider;

    private String clientModel;

    private String providerModel;

    private Boolean stream;

    private Double temperature;

    private Integer maxTokens;

    private List<AiCanonicalMessage> messages;

    private Map<String, Object> metadata;

    /**
     * OpenAI 形态的 {@code tools}：{@code [{"type":"function","function":{...}}]}。
     * <p>
     * 显式建模是为了给 Anthropic 侧的转换一个有类型的输入——此前它只能
     * {@code extra.get("tools")} 拿 Object 再强转，类型不对时靠运行期异常兜底。
     * <p>
     * 它<b>不是</b>白名单：同一份内容仍会经 {@code extra} 透传给 OpenAI 上游，
     * 所以建模本身不改变任何对外行为。
     */
    private List<Map<String, Object>> tools;

    /** OpenAI 形态的 {@code tool_choice}，结构随 {@link #tools} 的形态而定。 */
    private Object toolChoice;


    /**
     * 客户端原始扩展字段，由适配器按上游协议决定合并或裁剪。
     */
    private Map<String, Object> extra;
}
