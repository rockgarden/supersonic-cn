package com.tencent.supersonic.chat.server.agent;

import lombok.Data;

@Data
public class VisualConfig {

    private Boolean enableSimpleMode;

    private Boolean showDebugInfo;

    /**
     * Optional Agent-level prompt profile override:
     * blank/null = follow global s2.prompt.profile, "auto" = detect from dataset schema language,
     * or explicit profile name such as "zh-cn" / "en-us".
     */
    private String promptProfile;
}
