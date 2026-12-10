package com.harsh.hospitalmanagement.controller;

import com.harsh.hospitalmanagement.service.LgdDistrictDirectory;
import com.harsh.hospitalmanagement.service.LgdDistrictDirectory.StateOption;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.ZoneId;
import java.util.List;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/api/v2/discovery/districts")
public class PracticeDistrictController {
    private final LgdDistrictDirectory directory;
    private final String schedulingZoneId;

    public PracticeDistrictController(LgdDistrictDirectory directory) {
        this(directory, "Asia/Kolkata");
    }

    @Autowired
    public PracticeDistrictController(
            LgdDistrictDirectory directory,
            @Value("${hms.scheduling.zone-id:Asia/Kolkata}") String schedulingZoneId) {
        this.directory = directory;
        this.schedulingZoneId = ZoneId.of(schedulingZoneId != null && !schedulingZoneId.isBlank()
                ? schedulingZoneId.trim() : "Asia/Kolkata").getId();
    }

    @ModelAttribute
    void applySchedulingZoneHeader(HttpServletResponse response) {
        if (response != null) {
            response.setHeader("X-HMS-Scheduling-Zone", schedulingZoneId);
        }
    }

    @GetMapping
    public List<StateOption> statesAndDistricts() {
        return directory.practiceStates();
    }
}
