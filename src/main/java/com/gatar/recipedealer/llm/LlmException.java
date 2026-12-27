package com.gatar.recipedealer.llm;

/**
 * A failed Claude API call. {@link Kind#TRANSIENT} is retried (by the SDK, then by the job's backoff) and never moves
 * the cascade to the next step; the other kinds are not retried.
 */
public class LlmException extends Exception {

    public enum Kind {
        /** 5xx, overload, rate limit, timeout, connection problems. */
        TRANSIENT,
        /** Invalid key, missing permission, no credit: no request can succeed until someone fixes the account. */
        UNAVAILABLE,
        /** Any other 4xx: this request cannot succeed (e.g. an image the API does not accept). */
        REJECTED
    }

    /**
     * The prepaid credit is used up. The API has no error type of its own for it: HTTP 400
     * {@code invalid_request_error}, told apart by its message ({@link AnthropicClaudeClient}).
     */
    public static final String CREDIT_EXHAUSTED = "credit_exhausted";
    /** The spend limit set in the Console (HTTP 400) or the tier's monthly spend cap (HTTP 429) is reached. */
    public static final String SPEND_LIMIT_REACHED = "spend_limit_reached";

    private final Kind kind;
    private final String errorType;
    private final Integer httpStatus;

    public LlmException(Kind kind, String errorType, Integer httpStatus, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.errorType = errorType;
        this.httpStatus = httpStatus;
    }

    public Kind kind() {
        return kind;
    }

    /** API error type (e.g. {@code authentication_error}, {@code billing_error}) or a local one (e.g. {@code timeout}, {@link #CREDIT_EXHAUSTED}). */
    public String errorType() {
        return errorType;
    }

    public Integer httpStatus() {
        return httpStatus;
    }

    /** Every request fails until someone tops up the account, fixes its payment or raises its spend limit. */
    public boolean outOfCredit() {
        return CREDIT_EXHAUSTED.equals(errorType) || SPEND_LIMIT_REACHED.equals(errorType)
                || "billing_error".equals(errorType);
    }
}
