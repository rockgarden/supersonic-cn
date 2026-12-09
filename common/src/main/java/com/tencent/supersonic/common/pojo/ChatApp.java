package com.tencent.supersonic.common.pojo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class ChatApp implements Serializable {
    private String name;
    private String description;
    private String prompt;
    private boolean enable;
    private Boolean intercept;
    private Boolean resultCorrectionEnabled;
    private Integer chatModelId;
    private Double temperature;
    private Integer selfConsistencyNumber;
    private Integer version;
    private String status;
    @JsonIgnore
    private ChatModelConfig chatModelConfig;
    @JsonIgnore
    private AppModule appModule;
}
