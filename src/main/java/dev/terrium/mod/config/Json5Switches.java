package dev.terrium.mod.config;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads the subset of JSON5 that {@link TerriumConfig}'s file is: one object whose members all
 * have boolean values. Keys are identifiers or single- or double-quoted strings without escapes;
 * whitespace, {@code //} line comments and {@code /* *}{@code /} block comments may stand between
 * any two tokens; a comma may follow the last member. Anything else, a value other than
 * {@code true} or {@code false} included, is malformed. A repeated key keeps its last value, as
 * JSON5 parsers do.
 */
final class Json5Switches {
    private final String text;
    private int pos;

    Json5Switches(final String text) {
        this.text = text;
    }

    /** The members in the file's order. */
    Map<String, Boolean> read() throws MalformedException {
        Map<String, Boolean> members = new LinkedHashMap<>();
        this.skip();
        this.expect('{');
        this.skip();
        while (this.peek() != '}') {
            String key = this.key();
            this.skip();
            this.expect(':');
            this.skip();
            members.put(key, this.bool());
            this.skip();
            if (this.peek() == ',') {
                this.pos++;
                this.skip();
            } else if (this.peek() != '}') {
                throw this.error("expected ',' or '}'");
            }
        }
        this.pos++;
        this.skip();
        if (this.pos < this.text.length()) {
            throw this.error("expected the end of the file after the object");
        }
        return members;
    }

    private String key() throws MalformedException {
        int c = this.peek();
        if (c == '"' || c == '\'') {
            int start = ++this.pos;
            while (this.peek() != c) {
                int d = this.peek();
                if (d == -1 || d == '\\' || d == '\n' || d == '\r') {
                    throw this.error("a quoted key ends on its line, with no escape");
                }
                this.pos++;
            }
            return this.text.substring(start, this.pos++);
        }
        String word = this.word();
        if (word.isEmpty()) {
            throw this.error("expected a key or '}'");
        }
        return word;
    }

    private boolean bool() throws MalformedException {
        int start = this.pos;
        String word = this.word();
        if (word.equals("true")) {
            return true;
        }
        if (word.equals("false")) {
            return false;
        }
        this.pos = start;
        throw this.error("expected true or false");
    }

    private String word() {
        int start = this.pos;
        if (this.pos < this.text.length() && Character.isJavaIdentifierStart(this.text.charAt(this.pos))) {
            this.pos++;
            while (this.pos < this.text.length() && Character.isJavaIdentifierPart(this.text.charAt(this.pos))) {
                this.pos++;
            }
        }
        return this.text.substring(start, this.pos);
    }

    /** Skips whitespace (a byte order mark included) and comments. */
    private void skip() throws MalformedException {
        while (this.pos < this.text.length()) {
            char c = this.text.charAt(this.pos);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '﻿') {
                this.pos++;
            } else if (this.text.startsWith("//", this.pos)) {
                while (this.pos < this.text.length() && this.text.charAt(this.pos) != '\n' && this.text.charAt(this.pos) != '\r') {
                    this.pos++;
                }
            } else if (this.text.startsWith("/*", this.pos)) {
                int end = this.text.indexOf("*/", this.pos + 2);
                if (end < 0) {
                    throw this.error("a block comment is not closed");
                }
                this.pos = end + 2;
            } else {
                return;
            }
        }
    }

    private int peek() {
        return this.pos < this.text.length() ? this.text.charAt(this.pos) : -1;
    }

    private void expect(final char c) throws MalformedException {
        if (this.peek() != c) {
            throw this.error("expected '" + c + "'");
        }
        this.pos++;
    }

    private MalformedException error(final String what) {
        int line = 1;
        int column = 1;
        for (int i = 0; i < this.pos && i < this.text.length(); i++) {
            if (this.text.charAt(i) == '\n') {
                line++;
                column = 1;
            } else {
                column++;
            }
        }
        String where = this.pos < this.text.length() ? "line " + line + ", column " + column : "end of file";
        return new MalformedException(where + ": " + what);
    }

    /** The file is not the JSON5 this reads; the message says where and what was expected. */
    static final class MalformedException extends Exception {
        MalformedException(final String message) {
            super(message);
        }
    }
}
