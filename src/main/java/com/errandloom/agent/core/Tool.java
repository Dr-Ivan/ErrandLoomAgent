package com.errandloom.agent.core;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;

public interface Tool {
    Definition definition();

    String execute(Map<String, String> arguments) throws IOException;

    final class Rejected extends IOException {
        public Rejected(String message) {
            super(message);
        }
    }

    record Parameter(String description, boolean required) {
        public Parameter {
            Objects.requireNonNull(description, "У параметра инструмента должно быть описание.");
        }
    }

    record Definition(String name, String description, Map<String, Parameter> parameters) {
        public Definition {
            parameters = Map.copyOf(parameters);
        }

        public Definition(String name, String description) {
            this(name, description, Map.of());
        }

        void validateArguments(Map<String, String> arguments) {
            if (!parameters.keySet().containsAll(arguments.keySet())) {
                throw new IllegalArgumentException("Неизвестный параметр инструмента.");
            }
            for (var entry : parameters.entrySet()) {
                if (entry.getValue().required() && !arguments.containsKey(entry.getKey())) {
                    throw new IllegalArgumentException("Отсутствует обязательный параметр инструмента.");
                }
            }
        }
    }
}

