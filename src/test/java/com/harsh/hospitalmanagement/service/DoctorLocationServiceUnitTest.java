package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.entity.Doctor;
import com.harsh.hospitalmanagement.entity.DoctorApplication;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.ApplicationStatus;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.repository.AppointmentSlotRepository;
import com.harsh.hospitalmanagement.repository.DoctorApplicationRepository;
import com.harsh.hospitalmanagement.repository.DoctorLocationRepository;
import com.harsh.hospitalmanagement.repository.DoctorRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DoctorLocationServiceUnitTest {

    @Mock private DoctorRepository doctors;
    @Mock private UserRepository users;
    @Mock private DoctorLocationRepository locations;
    @Mock private AppointmentSlotRepository slots;
    @Mock private DoctorApplicationRepository applications;

    private final LgdDistrictDirectory districts = new LgdDistrictDirectory();

    @Test
    void updatePracticeDistrictLocksApplicationBeforeDoctorMatchingApplicationWorkflow() {
        DoctorManagementAccess access = new DoctorManagementAccess(doctors, users);
        DoctorLocationService service = new DoctorLocationService(
                access, locations, slots, districts, applications);

        User doctorUser = new User();
        doctorUser.setId(21L);
        doctorUser.setEmail("doc21@example.invalid");
        doctorUser.setRole(Role.DOCTOR);

        Doctor doctor = new Doctor();
        doctor.setId(5L);
        doctor.setUser(doctorUser);

        DoctorApplication app = new DoctorApplication();
        app.setId(77L);
        app.setUser(doctorUser);
        app.setStatus(ApplicationStatus.PENDING);
        app.setPracticeLgdDistrictCode(157);

        when(users.findRoleById(21L)).thenReturn(Optional.of(Role.DOCTOR));
        when(doctors.findUserIdById(5L)).thenReturn(Optional.of(21L));
        when(applications.findIdByUserId(21L)).thenReturn(Optional.of(77L));
        when(applications.findByIdForUpdate(77L)).thenReturn(Optional.of(app));
        when(doctors.findByIdForUpdate(5L)).thenReturn(Optional.of(doctor));
        when(users.findById(21L)).thenReturn(Optional.of(doctorUser));
        when(applications.isNotRejectedApplication(21L)).thenReturn(true);

        var updated = service.updatePracticeDistrict(5L, 9, 156, doctorAuth(doctorUser));

        assertThat(updated.districtCode()).isEqualTo(156);
        assertThat(app.getPracticeLgdDistrictCode()).isEqualTo(156);

        InOrder order = inOrder(applications, doctors);
        order.verify(applications).findIdByUserId(21L);
        order.verify(applications).findByIdForUpdate(77L);
        order.verify(doctors).findByIdForUpdate(5L);
        order.verify(applications).save(app);
    }

    @Test
    void updatePracticeDistrictStopsBeforeLockingDoctorWhenApplicationIsRejectedUnderLock() {
        DoctorManagementAccess access = new DoctorManagementAccess(doctors, users);
        DoctorLocationService service = new DoctorLocationService(
                access, locations, slots, districts, applications);

        User doctorUser = new User();
        doctorUser.setId(22L);
        doctorUser.setEmail("doc22@example.invalid");
        doctorUser.setRole(Role.DOCTOR);

        DoctorApplication app = new DoctorApplication();
        app.setId(88L);
        app.setUser(doctorUser);
        app.setStatus(ApplicationStatus.REJECTED);

        when(users.findRoleById(22L)).thenReturn(Optional.of(Role.DOCTOR));
        when(doctors.findUserIdById(6L)).thenReturn(Optional.of(22L));
        when(applications.findIdByUserId(22L)).thenReturn(Optional.of(88L));
        when(applications.findByIdForUpdate(88L)).thenReturn(Optional.of(app));

        assertThatThrownBy(() -> service.updatePracticeDistrict(6L, 9, 156, doctorAuth(doctorUser)))
                .isInstanceOf(ForbiddenException.class);

        verify(doctors, never()).findByIdForUpdate(any());
        verify(applications, never()).save(any());
    }

    private static Authentication doctorAuth(User user) {
        var account = new LocalAccount(user.getId(), user.getEmail());
        var principal = new LocalAccount.PasswordPrincipal(account, "", user.getRole());
        return UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
    }
}
