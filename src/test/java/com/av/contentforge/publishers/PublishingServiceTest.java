package com.av.contentforge.publishers;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;

class PublishingServiceTest {
    @Test
    void ghostAlwaysPublishesFullArticleInsteadOfPlatformSpecificSocialCopy() {
        Map<String, Object> draft = Map.of(
                "bodyMarkdown", "# Full article\n\nAll article sections.",
                "platformPosts", Map.of(
                        "GHOST", "Short social teaser.",
                        "LINKEDIN", "LinkedIn post."
                )
        );

        assertEquals(
                "# Full article\n\nAll article sections.",
                PublishingService.contentForPlatform("GHOST", draft)
        );
        assertEquals("LinkedIn post.", PublishingService.contentForPlatform("LINKEDIN", draft));
    }
}
