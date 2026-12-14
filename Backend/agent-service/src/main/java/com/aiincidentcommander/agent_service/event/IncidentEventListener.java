package com.aiincidentcommander.agent_service.event;

import com.aiincidentcommander.agent_service.client.CommandServiceClient;
import com.aiincidentcommander.agent_service.service.AiService;
import com.aiincidentcommander.agent_service.service.DiagnosticTools;
import com.aiincidentcommander.agent_service.service.ProposeActionTool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
@Slf4j
@RequiredArgsConstructor
public class IncidentEventListener {

    private final AiService aiService;
    private final DiagnosticTools diagnosticTools;
    private final CommandServiceClient commandServiceClient;

    @KafkaListener(topics = "incident.created", groupId = "agent-service-group")
    public void onIncidentCreated(IncidentEvent event) {
        log.info("Agent received incident.created: incidentId={}", event.getIncidentId());

        String serviceName = extractField(event, "serviceName", "unknown-service");
        String severity = extractField(event, "severity", "UNKNOWN");

        String prompt = """
                An incident was just created:
                - Service: %s
                - Severity: %s
                - Incident ID: %d

                Investigate using the available read-only diagnostic tools before deciding on anything.
                Call as many diagnostic tools as you need to form a grounded hypothesis.
                The tools return live readings. If a tool answers "UNKNOWN", treat that as missing
                evidence: do not guess a value and do not base your decision on it.

                Once you are confident, call proposeAction with the most appropriate remediation type:
                - RESTART_SERVICE when the service is up but failing or slow
                - SCALE_WORKER_PODS when work is piling up (high consumer lag)
                - CLEAR_KAFKA_DLQ when the service's dead-letter queue holds failed messages
                Give a clear rationale that quotes the readings you found. If nothing looks wrong,
                do not propose an action -- just explain why.
                """.formatted(serviceName, severity, event.getIncidentId());

        // The propose tool is created per incident, so it is tied to this incident only.
        ProposeActionTool proposeTool = new ProposeActionTool(commandServiceClient, event.getIncidentId());

        try {
            String res = aiService.call(prompt, diagnosticTools, proposeTool);
            log.info("Agent reasoning result for incidentId={}: {}", event.getIncidentId(), res);
        } catch (Exception ex) {
            // Swallow the error so Kafka does not redeliver the event and trigger the AI again.
            log.error("AI investigation failed for incidentId={}: {}", event.getIncidentId(), ex.getMessage());
        }
    }

    private String extractField(IncidentEvent event, String field, String fallBack) {
        if (event.getPayload() instanceof Map<?, ?> payloadMap) {
            Object value = payloadMap.get(field);
            if (value != null) return value.toString();
        }
        return fallBack;
    }
}