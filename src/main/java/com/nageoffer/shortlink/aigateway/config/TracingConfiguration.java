package com.nageoffer.shortlink.aigateway.config;

import com.nageoffer.shortlink.aigateway.config.AiGatewayProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class TracingConfiguration {

    @Bean
    public AiGatewayTracer aiGatewayTracer(AiGatewayProperties properties) {
        return new AiGatewayTracer(properties);
    }
}
