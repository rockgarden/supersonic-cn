package com.tencent.supersonic.auth.api.authentication.request;

import lombok.Data;

@Data
public class UserUpdateReq {

    private Long id;

    private String name;

    private String displayName;

    private String email;

    private Integer isAdmin;
}
