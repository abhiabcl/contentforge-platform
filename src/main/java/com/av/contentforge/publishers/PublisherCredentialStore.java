package com.av.contentforge.publishers;

import java.util.Map;

public interface PublisherCredentialStore {
    void save(String platform, Map<String, String> credentials);

    Map<String, String> resolve(String platform);

    boolean hasCredentials(String platform);

    void clear(String platform);
}
