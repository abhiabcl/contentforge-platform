package com.av.contentforge;

import com.av.contentforge.config.AiProperties;
import com.av.contentforge.config.ContentForgeAiProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties({ContentForgeAiProperties.class, AiProperties.class})
public class ContentforgePlatformApplication {

	public static void main(String[] args) {
		SpringApplication.run(ContentforgePlatformApplication.class, args);
	}

}
