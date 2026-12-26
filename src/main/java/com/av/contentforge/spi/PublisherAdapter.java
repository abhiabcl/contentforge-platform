package com.av.contentforge.spi;

public interface PublisherAdapter {
    String platform();
    PublishResult publish(PublishRequest request);
}
