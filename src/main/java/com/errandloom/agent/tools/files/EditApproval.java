package com.errandloom.agent.tools.files;

import java.io.IOException;

@FunctionalInterface
public interface EditApproval {
    boolean confirm(Preview preview) throws IOException;

    record Preview(String path, int line, String oldText, String newText) {}
}
