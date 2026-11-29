package com.errandloom.agent.cli;

import com.errandloom.agent.tools.files.EditApproval;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ConsoleEditApprovalTest {
    @Test
    void rejectsApprovalWithoutAnInteractiveTerminal() {
        var approval = new ConsoleEditApproval(null);

        assertFalse(approval.confirm(new EditApproval.Preview("notes.txt", 1, "старый", "новый")));
    }

    @Test
    void showsNewlinesEscapesAndBidiControlsAsTextInThePreview() {
        assertEquals("\"строка\\r\\n\\u001B[0m\\u202E\"", ConsoleEditApproval.quote("строка\r\n\u001B[0m\u202E"));
    }
}
