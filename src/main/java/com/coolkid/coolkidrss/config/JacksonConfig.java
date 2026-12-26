package com.coolkid.coolkidrss.config;

import tools.jackson.databind.ser.std.ToStringSerializer;
import tools.jackson.databind.module.SimpleModule;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class JacksonConfig {
    /** Retain the existing HTTP Long-as-string contract (including values beyond JS safe integers). */
    @Bean
    public SimpleModule longAsStringModule() {
        return new SimpleModule().addSerializer(Long.class, ToStringSerializer.instance)
                .addSerializer(Long.TYPE, ToStringSerializer.instance);
    }
}
