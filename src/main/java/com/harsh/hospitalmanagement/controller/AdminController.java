package com.harsh.hospitalmanagement.controller;

import com.harsh.hospitalmanagement.dto.AdminUserRequest;
import com.harsh.hospitalmanagement.dto.UserResponse;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.service.UserService;
import com.harsh.hospitalmanagement.security.LocalAccount;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/api/admin")
public class AdminController {

    private final UserService userService;

    public AdminController(UserService userService) {
        this.userService = userService;
    }

    @PostMapping("/users")
    public ResponseEntity<UserResponse> createStaffUser(
            @Valid @RequestBody AdminUserRequest request,
            Authentication authentication) {

        User user = userService.createStaffUser(request, LocalAccount.require(authentication));

        UserResponse response = new UserResponse();
        response.setId(user.getId());
        response.setEmail(user.getEmail());
        response.setRole(user.getRole());

        return ResponseEntity.ok(response);
    }
}
