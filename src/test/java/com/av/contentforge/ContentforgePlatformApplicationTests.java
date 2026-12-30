package com.av.contentforge;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
		"spring.datasource.url=jdbc:h2:mem:contentforge-test",
		"spring.datasource.username=sa",
		"spring.datasource.password=",
		"spring.flyway.enabled=false",
		"spring.jpa.hibernate.ddl-auto=none",
		"management.server.port=0"
})
class ContentforgePlatformApplicationTests {

	@Test
	void contextLoads() {
	}

}
