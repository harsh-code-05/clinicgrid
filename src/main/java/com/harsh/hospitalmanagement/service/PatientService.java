package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.dto.PatientProfileRequest;
import com.harsh.hospitalmanagement.dto.PatientRegisterRequest;
import com.harsh.hospitalmanagement.dto.PatientRequest;
import com.harsh.hospitalmanagement.entity.Patient;
import com.harsh.hospitalmanagement.entity.User;
import com.harsh.hospitalmanagement.enums.Role;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import com.harsh.hospitalmanagement.exception.ConflictException;
import com.harsh.hospitalmanagement.exception.ForbiddenException;
import com.harsh.hospitalmanagement.exception.ResourceNotFoundException;
import com.harsh.hospitalmanagement.repository.PatientRepository;
import com.harsh.hospitalmanagement.repository.UserRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

@Service
public class PatientService {

    private final PatientRepository patientRepository;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    @Autowired(required = false)
    private DatabaseIdentityWrites identityWrites;

    public PatientService(
            PatientRepository patientRepository,
            UserRepository userRepository) {
        this(patientRepository, userRepository, new BCryptPasswordEncoder());
    }

    @Autowired
    public PatientService(
            PatientRepository patientRepository,
            UserRepository userRepository,
            @Autowired(required = false) PasswordEncoder passwordEncoder) {
        this.patientRepository = patientRepository;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder != null ? passwordEncoder : new BCryptPasswordEncoder();
    }

    public Patient getPatientById(Long id) {
        return patientRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Patient not found"));
    }

    public Patient savePatient(Patient patient) {
        return patientRepository.save(patient);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Patient registerPatient(PatientRegisterRequest request) {
        if (request == null) {
            throw new BadRequestException("Registration details are required");
        }

        String trimmedEmail = TextInputSanitizer.requireBoundedText(request.getEmail(), 255, "Email");
        String normalizedEmail = trimmedEmail.toLowerCase(Locale.ROOT);
        TextInputSanitizer.requireValidBcryptPassword(request.getPassword());
        if (userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw new BadRequestException("Email already exists");
        }
        String firstName = TextInputSanitizer.requireBoundedText(request.getFirstName(), 255, "First name");
        String lastName = TextInputSanitizer.requireBoundedText(request.getLastName(), 255, "Last name");
        String gender = TextInputSanitizer.requireBoundedText(request.getGender(), 255, "Gender");
        String phone = TextInputSanitizer.requireBoundedText(request.getPhone(), 255, "Phone");

        User user = new User();
        user.setEmail(normalizedEmail);
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setRole(Role.PATIENT);
        User savedUser = identityWrites != null ? identityWrites.registerPatient(user) : userRepository.save(user);

        Patient patient = new Patient();
        patient.setUser(savedUser);
        patient.setFirstName(firstName);
        patient.setLastName(lastName);
        patient.setDateOfBirth(request.getDateOfBirth());
        patient.setGender(gender);
        patient.setPhone(phone);

        return patientRepository.save(patient);
    }

    public Patient createPatient(PatientRequest request) {

        User user = userRepository.findById(request.getUserId())
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        String firstName = TextInputSanitizer.requireBoundedText(request.getFirstName(), 255, "First name");
        String lastName = TextInputSanitizer.requireBoundedText(request.getLastName(), 255, "Last name");
        String gender = TextInputSanitizer.requireBoundedText(request.getGender(), 255, "Gender");
        String phone = TextInputSanitizer.requireBoundedText(request.getPhone(), 255, "Phone");

        Patient patient = new Patient();

        patient.setUser(user);
        patient.setFirstName(firstName);
        patient.setLastName(lastName);
        patient.setDateOfBirth(request.getDateOfBirth());
        patient.setGender(gender);
        patient.setPhone(phone);

        return patientRepository.save(patient);
    }

    public Patient getPatientByIdForUser(
            Long patientId,
            Long userId,
            boolean admin) {

        if (userId == null) {
            throw new ForbiddenException("Authenticated account is required");
        }
        Role actorRole = userRepository.findRoleById(userId)
                .orElseThrow(() -> new ForbiddenException("Account no longer exists or is inactive"));

        Patient patient = patientRepository.findById(patientId)
                .orElseThrow(() ->
                        new ResourceNotFoundException("Patient not found"));

        if (admin) {
            if (actorRole != Role.ADMIN) {
                throw new ForbiddenException("Admin access is required");
            }
            return patient;
        }

        if (!userId.equals(patient.getUser().getId())) {
            throw new ForbiddenException(
                    "You are not allowed to access this patient");
        }

        return patient;
    }

    public Patient getPatientByUserId(Long userId) {
        return patientRepository.findByUser_Id(userId)
                .orElseThrow(() -> new ResourceNotFoundException("Patient profile not found for user"));
    }

    public Patient createMyPatientProfile(Long userId, PatientProfileRequest request) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        if (user.getRole() != Role.PATIENT) {
            throw new ForbiddenException("Only users with role PATIENT can create a patient profile");
        }

        if (patientRepository.findByUser_Id(userId).isPresent()) {
            throw new ConflictException("Patient profile already exists for this user");
        }

        String firstName = TextInputSanitizer.requireBoundedText(request.getFirstName(), 50, "First name");
        String lastName = TextInputSanitizer.requireBoundedText(request.getLastName(), 50, "Last name");
        String gender = TextInputSanitizer.requireBoundedText(request.getGender(), 255, "Gender");
        String phone = TextInputSanitizer.requireBoundedText(request.getPhone(), 255, "Phone");

        Patient patient = new Patient();
        patient.setUser(user);
        patient.setFirstName(firstName);
        patient.setLastName(lastName);
        patient.setDateOfBirth(request.getDateOfBirth());
        patient.setGender(gender);
        patient.setPhone(phone);

        try {
            return patientRepository.save(patient);
        } catch (DataIntegrityViolationException ex) {
            if (isUniqueConstraintViolation(ex)) {
                throw new ConflictException("Patient profile already exists for this user");
            }
            throw ex;
        }
    }

    private static boolean isUniqueConstraintViolation(Throwable ex) {
        boolean sawSqlException = false;
        Throwable cursor = ex;
        for (int depth = 0; cursor != null && depth < 16; depth++) {
            if (cursor instanceof java.sql.SQLException sqlEx) {
                sawSqlException = true;
                if ("23505".equals(sqlEx.getSQLState())) {
                    return true;
                }
            }
            cursor = cursor.getCause();
        }
        if (sawSqlException) {
            return false;
        }
        String message = ex.getMessage();
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("unique") || lower.contains("duplicate");
    }
}
