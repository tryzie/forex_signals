package com.smtbot.utils;

import java.util.ArrayList;
import java.util.List;

/**
 * Minimal local stand-in for ke.co.skyworld.smp.query_manager.beans.TransactionWrapper
 * (same method names) so this bot has no private-library dependency.
 * As in the original, addError() does not set hasErrors: set it explicitly.
 */
public class TransactionWrapper<T> {

    private boolean hasErrors;
    private int statusCode = 200;
    private final List<String> errors = new ArrayList<>();
    private final List<String> messages = new ArrayList<>();
    private T data;

    public TransactionWrapper() {
    }

    public TransactionWrapper(T data) {
        this.data = data;
    }

    public static <T> TransactionWrapper<T> error(int statusCode, String error) {
        TransactionWrapper<T> w = new TransactionWrapper<>();
        w.setHasErrors(true);
        w.setStatusCode(statusCode);
        w.addError(error);
        return w;
    }

    public boolean hasErrors() {
        return hasErrors;
    }

    public void setHasErrors(boolean hasErrors) {
        this.hasErrors = hasErrors;
    }

    public int getStatusCode() {
        return statusCode;
    }

    public void setStatusCode(int statusCode) {
        this.statusCode = statusCode;
    }

    public void addError(String error) {
        errors.add(error);
    }

    public String getErrors() {
        return String.join("\n", errors);
    }

    public List<String> getErrorsAsList() {
        return errors;
    }

    public void addMessage(String message) {
        messages.add(message);
    }

    public List<String> getMessages() {
        return messages;
    }

    public T getData() {
        return data;
    }

    public void setData(T data) {
        this.data = data;
    }
}
