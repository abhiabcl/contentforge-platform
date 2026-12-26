package com.av.contentforge.spi;

public enum RunState {
    CREATED,
    RUNNING,
    PENDING_APPROVAL,
    APPROVED,
    SCHEDULED,
    PUBLISHING,
    PUBLISHED,
    PARTIAL_FAILURE,
    FAILED_PUBLISH,
    FAILED_RETRYABLE,
    FAILED_TERMINAL,
    REJECTED,
    CANCELLED;

    public boolean canTransitionTo(RunState next) {
        return switch (this) {
            case CREATED -> next == RUNNING || next == CANCELLED;
            case RUNNING -> next == PENDING_APPROVAL || next == FAILED_RETRYABLE || next == FAILED_TERMINAL;
            case FAILED_RETRYABLE -> next == RUNNING || next == FAILED_TERMINAL;
            case PENDING_APPROVAL -> next == APPROVED || next == SCHEDULED || next == RUNNING || next == REJECTED || next == CANCELLED;
            case APPROVED, SCHEDULED -> next == PUBLISHING || next == CANCELLED;
            case PUBLISHING -> next == PUBLISHED || next == PARTIAL_FAILURE || next == FAILED_PUBLISH;
            case PARTIAL_FAILURE, FAILED_PUBLISH -> next == PUBLISHING || next == FAILED_TERMINAL;
            case PUBLISHED, FAILED_TERMINAL, REJECTED, CANCELLED -> false;
        };
    }
}