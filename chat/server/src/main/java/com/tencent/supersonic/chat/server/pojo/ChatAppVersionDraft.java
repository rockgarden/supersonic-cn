package com.tencent.supersonic.chat.server.pojo;

import lombok.Data;

@Data
public class ChatAppVersionDraft {

    private Integer agentId;

    private String appKey;

    private Integer version;

    private String prompt;

    private Integer chatModelId;

    private Boolean enable;

    private Boolean intercept;

    private Boolean resultCorrectionEnabled;

    private Double temperature;

    private Integer selfConsistencyNumber;
}
