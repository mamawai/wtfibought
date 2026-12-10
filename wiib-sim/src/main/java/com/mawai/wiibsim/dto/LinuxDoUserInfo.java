package com.mawai.wiibsim.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

@Data
public class LinuxDoUserInfo {

    private Long id;

    private String username;

    @JsonProperty("avatar_url")
    private String avatarUrl;
}

