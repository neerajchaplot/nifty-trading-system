package com.the3Cgrp.zupptrade.core.futures;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Provides the shared futures exit rule (trailing stop + target/stop walk) to every agent, so
 * Agent 3's intraday checks and Agent 5's close replay use one implementation and one config.
 */
@AutoConfiguration
@EnableConfigurationProperties(TrailingStopProperties.class)
public class FuturesExitAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public FuturesExitEngine futuresExitEngine(TrailingStopProperties props) {
        return new FuturesExitEngine(props);
    }
}
