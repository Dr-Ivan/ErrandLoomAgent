package com.errandloom.agent.core;


import java.io.IOException;
import java.util.List;

@FunctionalInterface
public interface ModelGateway {
    Message.Assistant complete(List<Message> history, List<Tool.Definition> tools) throws IOException;
}