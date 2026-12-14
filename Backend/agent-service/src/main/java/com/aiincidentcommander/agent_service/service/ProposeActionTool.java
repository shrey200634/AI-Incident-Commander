package com.aiincidentcommander.agent_service.service;

import com.aiincidentcommander.agent_service.client.CommandServiceClient;
import com.aiincidentcommander.agent_service.dto.ProposedActionDto;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;


@Slf4j
public class ProposeActionTool {

    private final CommandServiceClient commandServiceClient;
    private final Long incidentId;

    public ProposeActionTool(CommandServiceClient commandServiceClient, Long incidentId) {
        this.commandServiceClient = commandServiceClient;
        this.incidentId = incidentId;
    }

    @Tool(description = "Propose a remediation action for the current incident. " +
            "This is the ONLY way to act on an incident -- it does not execute anything, " +
            "it only proposes and requires human approval.")
    public String proposeAction(String actionType, String rationale) {
        log.info("[TOOL] proposeAction(incidentId={}, actionType={}, rationale={})", incidentId, actionType, rationale);
        ProposedActionDto dto = ProposedActionDto.builder()
                .actionType(actionType)
                .rationale(rationale)
                .build();
        commandServiceClient.proposeAction(incidentId, dto);
        return "Action proposed successfully and is now awaiting human approval.";
    }
}