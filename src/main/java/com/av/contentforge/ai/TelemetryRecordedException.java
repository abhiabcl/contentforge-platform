package com.av.contentforge.ai;

public class TelemetryRecordedException extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private final boolean telemetryAlreadyRecorded;

    public TelemetryRecordedException(String message) {
        this(message, null, false);
    }

    public TelemetryRecordedException(String message, Throwable cause) {
        this(message, cause, false);
    }

    public TelemetryRecordedException(String message, Throwable cause, boolean telemetryAlreadyRecorded) {
        super(message, cause);
        this.telemetryAlreadyRecorded = telemetryAlreadyRecorded;
    }

    public boolean isTelemetryAlreadyRecorded() {
        return telemetryAlreadyRecorded;
    }
}