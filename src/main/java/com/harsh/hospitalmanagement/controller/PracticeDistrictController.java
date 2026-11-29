package com.harsh.hospitalmanagement.controller;

import com.harsh.hospitalmanagement.service.LgdDistrictDirectory;
import com.harsh.hospitalmanagement.service.LgdDistrictDirectory.StateOption;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v2/discovery/districts")
public class PracticeDistrictController {
    private final LgdDistrictDirectory directory;

    public PracticeDistrictController(LgdDistrictDirectory directory) {
        this.directory = directory;
    }

    @GetMapping
    public List<StateOption> statesAndDistricts() {
        return directory.practiceStates();
    }
}
