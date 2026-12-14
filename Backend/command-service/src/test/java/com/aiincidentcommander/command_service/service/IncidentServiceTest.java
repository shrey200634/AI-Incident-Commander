package com.aiincidentcommander.command_service.service;

import com.aiincidentcommander.command_service.config.KafkaTopicConfig;
import com.aiincidentcommander.command_service.dto.RemediationActionResponse;
import com.aiincidentcommander.command_service.dto.UpdateStatusRequest;
import com.aiincidentcommander.command_service.event.IncidentEvent;
import com.aiincidentcommander.command_service.event.KafkaEventPublisher;
import com.aiincidentcommander.command_service.exception.InvalidStateTransitionException;
import com.aiincidentcommander.command_service.model.ActionStatus;
import com.aiincidentcommander.command_service.model.Incident;
import com.aiincidentcommander.command_service.model.IncidentStatus;
import com.aiincidentcommander.command_service.model.RemediationAction;
import com.aiincidentcommander.command_service.repository.IncidentRep;
import com.aiincidentcommander.command_service.repository.RemediationActionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the core rules of the command side. The database, Kafka and Docker
 * are replaced by mocks, so these tests run in milliseconds and need nothing running.
 */
@ExtendWith(MockitoExtension.class)
class IncidentServiceTest {

    private static final Long INCIDENT_ID = 1L;
    private static final Long ACTION_ID = 10L;

    @Mock private IncidentRep incidentRep;
    @Mock private RemediationActionRepository actionRepository;
    @Mock private KafkaEventPublisher kafkaEventPublisher;
    @Mock private DockerExecutionService dockerExecutionService;
    @Mock private KafkaAdminService kafkaAdminService;

    @InjectMocks private IncidentService service;

    // ---------- helpers ----------

    private Incident givenIncident(IncidentStatus status) {
        Incident incident = Incident.builder()
                .id(INCIDENT_ID)
                .serviceName("demo-target")
                .severity("HIGH")
                .status(status)
                .build();
        when(incidentRep.findById(INCIDENT_ID)).thenReturn(Optional.of(incident));
        return incident;
    }

    private RemediationAction givenAction(ActionStatus status) {
        RemediationAction action = RemediationAction.builder()
                .id(ACTION_ID)
                .incidentId(INCIDENT_ID)
                .actionType("RESTART_SERVICE")
                .rationale("error rate is high")
                .status(status)
                .build();
        when(actionRepository.findById(ACTION_ID)).thenReturn(Optional.of(action));
        return action;
    }

    // ---------- approve ----------

    @Test
    @DisplayName("Approving a proposed action records the approver and publishes one event")
    void approveProposedAction() {
        Incident incident = givenIncident(IncidentStatus.ACTION_PROPOSED);
        RemediationAction action = givenAction(ActionStatus.PROPOSED);

        RemediationActionResponse response = service.approveAction(INCIDENT_ID, ACTION_ID, "admin");

        assertEquals(ActionStatus.APPROVED, action.getStatus());
        assertEquals("admin", action.getApprovedBy());
        assertEquals("admin", response.getApprovedBy());
        assertEquals(IncidentStatus.WAITING_APPROVAL, incident.getStatus());
        verify(kafkaEventPublisher, times(1))
                .publish(eq(KafkaTopicConfig.TOPIC_ACTION_APPROVED), eq(INCIDENT_ID), any(IncidentEvent.class));
    }

    @Test
    @DisplayName("Approving an already approved action changes nothing and publishes nothing")
    void approveIsIdempotent() {
        givenIncident(IncidentStatus.WAITING_APPROVAL);
        RemediationAction action = givenAction(ActionStatus.APPROVED);
        action.setApprovedBy("admin");

        service.approveAction(INCIDENT_ID, ACTION_ID, "someone-else");

        assertEquals("admin", action.getApprovedBy());
        verify(kafkaEventPublisher, never()).publish(anyString(), anyLong(), any(IncidentEvent.class));
    }

    @Test
    @DisplayName("An executed action cannot be approved again")
    void approveExecutedActionIsRejected() {
        givenIncident(IncidentStatus.EXECUTING);
        givenAction(ActionStatus.EXECUTED);

        assertThrows(InvalidStateTransitionException.class,
                () -> service.approveAction(INCIDENT_ID, ACTION_ID, "admin"));
    }

    // ---------- execute ----------

    @Test
    @DisplayName("An action that was never approved cannot be executed, and Docker is not touched")
    void executeWithoutApprovalIsRejected() {
        givenIncident(IncidentStatus.ACTION_PROPOSED);
        givenAction(ActionStatus.PROPOSED);

        assertThrows(InvalidStateTransitionException.class,
                () -> service.executeAction(INCIDENT_ID, ACTION_ID));

        verify(dockerExecutionService, never()).restartService(anyString());
    }

    @Test
    @DisplayName("A successful restart marks the action EXECUTED and publishes action.executed")
    void executeApprovedActionSucceeds() {
        Incident incident = givenIncident(IncidentStatus.WAITING_APPROVAL);
        RemediationAction action = givenAction(ActionStatus.APPROVED);
        when(dockerExecutionService.restartService("demo-target")).thenReturn(true);

        service.executeAction(INCIDENT_ID, ACTION_ID);

        assertEquals(ActionStatus.EXECUTED, action.getStatus());
        assertNotNull(action.getExecutedAt());
        assertEquals(IncidentStatus.EXECUTING, incident.getStatus());
        verify(kafkaEventPublisher, times(1))
                .publish(eq(KafkaTopicConfig.TOPIC_ACTION_EXECUTED), eq(INCIDENT_ID), any(IncidentEvent.class));
    }

    @Test
    @DisplayName("A failed restart is reported as a failure: the action stays APPROVED and no event is published")
    void executeFailureIsNotRecordedAsSuccess() {
        Incident incident = givenIncident(IncidentStatus.WAITING_APPROVAL);
        RemediationAction action = givenAction(ActionStatus.APPROVED);
        when(dockerExecutionService.restartService("demo-target")).thenReturn(false);

        assertThrows(RuntimeException.class, () -> service.executeAction(INCIDENT_ID, ACTION_ID));

        assertEquals(ActionStatus.APPROVED, action.getStatus());
        assertEquals(IncidentStatus.WAITING_APPROVAL, incident.getStatus());
        verify(kafkaEventPublisher, never()).publish(anyString(), anyLong(), any(IncidentEvent.class));
    }

    @Test
    @DisplayName("Executing twice restarts the container only once")
    void executeIsIdempotent() {
        givenIncident(IncidentStatus.WAITING_APPROVAL);
        givenAction(ActionStatus.APPROVED);
        when(dockerExecutionService.restartService("demo-target")).thenReturn(true);

        service.executeAction(INCIDENT_ID, ACTION_ID);
        service.executeAction(INCIDENT_ID, ACTION_ID);

        verify(dockerExecutionService, times(1)).restartService("demo-target");
    }

    // ---------- incident state machine ----------

    @ParameterizedTest(name = "{0} -> {1} is allowed")
    @CsvSource({
            "NEW, INVESTIGATING",
            "NEW, RESOLVED",
            "INVESTIGATING, ACTION_PROPOSED",
            "WAITING_APPROVAL, INVESTIGATING",
            "EXECUTING, ROLLBACK",
            "MONITORING, RESOLVED",
            "ROLLBACK, INVESTIGATING",
            "EXECUTING, ESCALATED"
    })
    void allowedTransitions(IncidentStatus from, IncidentStatus to) {
        Incident incident = givenIncident(from);

        service.updateIncidentStatus(INCIDENT_ID, statusRequest(to.name()));

        assertEquals(to, incident.getStatus());
    }

    @ParameterizedTest(name = "{0} -> {1} is rejected")
    @CsvSource({
            "NEW, EXECUTING",
            "NEW, MONITORING",
            "INVESTIGATING, WAITING_APPROVAL",
            "ACTION_PROPOSED, EXECUTING",
            "RESOLVED, INVESTIGATING",
            "RESOLVED, ESCALATED",
            "ESCALATED, RESOLVED",
            "ESCALATED, NEW"
    })
    void rejectedTransitions(IncidentStatus from, IncidentStatus to) {
        Incident incident = givenIncident(from);

        assertThrows(InvalidStateTransitionException.class,
                () -> service.updateIncidentStatus(INCIDENT_ID, statusRequest(to.name())));

        assertEquals(from, incident.getStatus());
        verify(kafkaEventPublisher, never()).publish(anyString(), anyLong(), any(IncidentEvent.class));
    }

    @Test
    @DisplayName("An unknown status name is rejected")
    void unknownStatusIsRejected() {
        givenIncident(IncidentStatus.NEW);

        assertThrows(InvalidStateTransitionException.class,
                () -> service.updateIncidentStatus(INCIDENT_ID, statusRequest("BANANA")));
    }

    private UpdateStatusRequest statusRequest(String target) {
        UpdateStatusRequest request = new UpdateStatusRequest();
        request.setTargetStatus(target);
        request.setReason("test");
        return request;
    }
}
