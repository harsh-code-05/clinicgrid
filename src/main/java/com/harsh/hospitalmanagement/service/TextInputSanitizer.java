package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.dto.ValidBcryptPassword;
import com.harsh.hospitalmanagement.exception.BadRequestException;

import java.nio.charset.StandardCharsets;

public final class TextInputSanitizer {

    private TextInputSanitizer() {
    }

    public static String requireBoundedText(String value, int maxLength, String label) {
        if (value != null && value.indexOf('\0') >= 0) {
            throw new BadRequestException(label + " cannot contain NUL characters");
        }
        if (value == null || value.isBlank()) {
            throw new BadRequestException(label + " is required and must be at most " + maxLength + " characters");
        }
        String stripped = value.strip();
        if (stripped.length() > maxLength) {
            throw new BadRequestException(label + " is required and must be at most " + maxLength + " characters");
        }
        return stripped;
    }

    static String optionalBoundedText(String value, int maxLength, String label) {
        if (value == null) {
            return null;
        }
        if (value.indexOf('\0') >= 0) {
            throw new BadRequestException(label + " cannot contain NUL characters");
        }
        if (value.isBlank()) {
            return null;
        }
        String stripped = value.strip();
        if (stripped.length() > maxLength) {
            throw new BadRequestException(label + " must be at most " + maxLength + " characters");
        }
        return stripped;
    }

    static void rejectNulCharacters(String value, String label) {
        if (value != null && value.indexOf('\0') >= 0) {
            throw new BadRequestException(label + " cannot contain NUL characters");
        }
    }

    public static void requireValidBcryptPassword(String password) {
        if (password == null || password.isBlank()) {
            throw new BadRequestException("Password is required");
        }
        if (password.indexOf('\0') >= 0) {
            throw new BadRequestException("Password cannot contain NUL characters");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > ValidBcryptPassword.MAX_UTF8_BYTES) {
            throw new BadRequestException("Password must not exceed 72 UTF-8 bytes");
        }
    }
}
