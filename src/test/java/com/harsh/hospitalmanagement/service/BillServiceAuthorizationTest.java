package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.dto.RecordPaymentRequest;
import com.harsh.hospitalmanagement.dto.VoidBillRequest;
import com.harsh.hospitalmanagement.enums.BillStatus;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.repository.AppointmentRepository;
import com.harsh.hospitalmanagement.repository.BillRepository;
import com.harsh.hospitalmanagement.repository.PatientRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import com.harsh.hospitalmanagement.security.LocalAccount;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillServiceAuthorizationTest {

    @Mock
    private BillRepository billRepository;

    @Mock
    private AppointmentRepository appointmentRepository;

    @Mock
    private PatientRepository patientRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private AuditLogService auditLogService;

    private BillService billService;

    @BeforeEach
    void setUp() {
        billService = new BillService(
                billRepository,
                appointmentRepository,
                patientRepository,
                userRepository,
                auditLogService,
                Clock.fixed(Instant.parse("2030-01-15T10:00:00Z"), ZoneId.of("Asia/Kolkata"))
        );
    }

    @Test
    void adminOperationsRejectStaleAdminClaimWhenDatabaseRoleIsNotAdmin() {
        LocalAccount demotedAdmin = new LocalAccount(10L, "demoted.admin@test.invalid");
        when(userRepository.findRoleById(10L)).thenReturn(Optional.of(Role.PATIENT));

        RecordPaymentRequest paymentRequest = new RecordPaymentRequest();
        paymentRequest.setPaymentMethod("CASH");
        VoidBillRequest voidRequest = new VoidBillRequest();
        voidRequest.setReason("Duplicate invoice");

        assertThatThrownBy(() -> billService.generateBillForAppointment(101L, demotedAdmin, "ROLE_ADMIN"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> billService.markBillAsPaid(201L, paymentRequest, demotedAdmin, "ROLE_ADMIN"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> billService.voidBill(201L, voidRequest, demotedAdmin, "ROLE_ADMIN"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> billService.getAllBills(BillStatus.UNPAID, demotedAdmin, "ROLE_ADMIN"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> billService.getBillById(201L, demotedAdmin, "ROLE_ADMIN"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> billService.getBillForAppointment(101L, demotedAdmin, "ROLE_ADMIN"))
                .isInstanceOf(ForbiddenException.class);

        verifyNoInteractions(billRepository, appointmentRepository, patientRepository, auditLogService);
    }

    @Test
    void patientOperationsRejectStalePatientClaimWhenPromotedOrDeletedInDatabase() {
        LocalAccount promotedUser = new LocalAccount(20L, "promoted@test.invalid");
        when(userRepository.findRoleById(20L)).thenReturn(Optional.of(Role.DOCTOR));

        assertThatThrownBy(() -> billService.getPatientBills(promotedUser, "ROLE_PATIENT"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> billService.getBillById(201L, promotedUser, "ROLE_PATIENT"))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> billService.getBillForAppointment(101L, promotedUser, "ROLE_PATIENT"))
                .isInstanceOf(ForbiddenException.class);

        when(userRepository.findRoleById(20L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> billService.getPatientBills(promotedUser, "ROLE_PATIENT"))
                .isInstanceOf(ForbiddenException.class);

        verifyNoInteractions(billRepository, appointmentRepository, patientRepository, auditLogService);
    }
}
