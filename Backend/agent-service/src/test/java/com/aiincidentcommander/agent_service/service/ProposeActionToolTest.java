package com.aiincidentcommander.agent_service.service;

import com.aiincidentcommander.agent_service.client.CommandServiceClient;
import com.aiincidentcommander.agent_service.dto.ProposedActionDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class ProposeActionToolTest {

    @Test
    @DisplayName("A proposal is sent to the command service with the action type and rationale")
    void proposesOnItsIncident() {
        CommandServiceClient client = mock(CommandServiceClient.class);
        ProposeActionTool tool = new ProposeActionTool(client, 7L);

        tool.proposeAction("RESTART_SERVICE", "error rate is 48%");

        ArgumentCaptor<ProposedActionDto> sent = ArgumentCaptor.forClass(ProposedActionDto.class);
        verify(client).proposeAction(eq(7L), sent.capture());
        assertEquals("RESTART_SERVICE", sent.getValue().getActionType());
        assertEquals("error rate is 48%", sent.getValue().getRationale());
    }

    @Test
    @DisplayName("Two incidents investigated at the same time each get their own proposal")
    void toolsForDifferentIncidentsDoNotMix() {
        CommandServiceClient client = mock(CommandServiceClient.class);
        ProposeActionTool first = new ProposeActionTool(client, 1L);
        ProposeActionTool second = new ProposeActionTool(client, 2L);

        second.proposeAction("SCALE_WORKER_PODS", "lag is growing");
        first.proposeAction("RESTART_SERVICE", "errors are high");

        verify(client, times(1)).proposeAction(eq(1L), any(ProposedActionDto.class));
        verify(client, times(1)).proposeAction(eq(2L), any(ProposedActionDto.class));
    }
}
