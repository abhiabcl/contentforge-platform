package com.av.contentforge.publishers;

import com.av.contentforge.spi.PublishRequest;
import com.av.contentforge.spi.PublishResult;
import com.av.contentforge.spi.PublisherAdapter;

public interface RepublishablePublisherAdapter extends PublisherAdapter {
    PublishResult republish(PublishRequest request, String externalId);
}
