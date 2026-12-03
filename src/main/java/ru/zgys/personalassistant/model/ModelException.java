package ru.zgys.personalassistant.model;

public final class ModelException extends RuntimeException {
    public enum Reason {
        UNAVAILABLE,
        INVALID_RESPONSE
    }

    private final Reason reason;

    private ModelException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    static ModelException unavailable() {
        return new ModelException(Reason.UNAVAILABLE, "Сервис модели недоступен.");
    }

    static ModelException invalidResponse() {
        return new ModelException(Reason.INVALID_RESPONSE, "Модель вернула некорректный ответ.");
    }

    public Reason reason() {
        return reason;
    }
}
