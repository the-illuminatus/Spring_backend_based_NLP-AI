package com.querypilot.exception;

import com.querypilot.constant.ApplicationConstants;

/**
 * The PostgreSQL knowledge store cannot be used now: it is down, or not set up correctly. Answered
 * with HTTP 503. The message is always the same safe text; the cause is for diagnosis only.
 */
public class KnowledgeStoreUnavailableException extends RuntimeException {

    public KnowledgeStoreUnavailableException(Throwable cause) {
        super(ApplicationConstants.KNOWLEDGE_STORE_UNAVAILABLE_MESSAGE, cause);
    }
}
