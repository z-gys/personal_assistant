package ru.zgys.personalassistant.model;

public final class ModelException extends RuntimeException {
    public enum Reason {
        UNAVAILABLE,
        CONTEXT_LIMIT,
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

    static ModelException contextLimit() {
        return new ModelException(Reason.CONTEXT_LIMIT, "Запрос превышает контекст модели.");
    }

    public Reason reason() {
        return reason;
    }
}
