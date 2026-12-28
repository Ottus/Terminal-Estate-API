package com.bank.pos.shared;

public final class DomainExceptions {

    private DomainExceptions() {
    }

    public static class BadRequestException extends RuntimeException {
        public BadRequestException(String message) {
            super(message);
        }
    }

    public static class ResourceForbiddenException extends RuntimeException {
        public ResourceForbiddenException(String message) {
            super(message);
        }
    }

    public static class ConflictException extends RuntimeException {
        public ConflictException(String message) {
            super(message);
        }
    }

    public static class NotImplementedBoundaryException extends RuntimeException {
        public NotImplementedBoundaryException(String message) {
            super(message);
        }
    }

    public static class ServiceUnavailableException extends RuntimeException {
        public ServiceUnavailableException(String message) {
            super(message);
        }

        public ServiceUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
