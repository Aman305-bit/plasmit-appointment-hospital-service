package com.plasmit.appointment.hospital.service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import com.plasmit.appointment.hospital.exception.ApiException;
import com.plasmit.appointment.hospital.repository.AppointmentRepository;
import com.plasmit.appointment.hospital.repository.AppointmentRepository.AppointmentRecord;
import com.plasmit.appointment.hospital.repository.AppointmentRepository.SlotResponse;
import com.plasmit.appointment.hospital.security.SecurityConfig.CurrentUser;
import com.plasmit.appointment.hospital.security.SecurityConfig.TenantContext;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AppointmentService {

    private static final Logger log = LoggerFactory.getLogger(AppointmentService.class);

    private final AppointmentRepository repository;

    public AppointmentService(AppointmentRepository repository) {
        this.repository = repository;
    }

    public List<AppointmentRecord> listAppointments(
            LocalDate date,
            String status,
            Long doctorId,
            Long patientId,
            Integer page,
            Integer size
    ) {

        CurrentUser currentUser = requireUser();
        requirePermission(currentUser, "appointments.view");

        int safePage = page == null || page < 1 ? 1 : page;
        int safeSize = size == null || size < 1 ? 20 : Math.min(size, 100);
        int offset = (safePage - 1) * safeSize;

        log.info("List appointments request. userId={} tenantId={} hospitalId={} branchId={} date={} status={}",
                currentUser.getUserId(),
                currentUser.getTenantId(),
                currentUser.getHospitalId(),
                currentUser.getBranchId(),
                date,
                status);

        return repository.findAppointments(
                currentUser.getTenantId(),
                currentUser.getHospitalId(),
                currentUser.getBranchId(),
                date,
                status,
                doctorId,
                patientId,
                safeSize,
                offset
        );
    }

    public List<AppointmentRecord> todayAppointments() {
        return listAppointments(LocalDate.now(), null, null, null, 1, 100);
    }

    public AppointmentRecord getAppointment(Long appointmentId) {

        CurrentUser currentUser = requireUser();
        requirePermission(currentUser, "appointments.view");

        log.info("Appointment detail request. appointmentId={} tenantId={} hospitalId={}",
                appointmentId,
                currentUser.getTenantId(),
                currentUser.getHospitalId());

        return repository.findById(
                appointmentId,
                currentUser.getTenantId(),
                currentUser.getHospitalId(),
                currentUser.getBranchId()
        ).orElseThrow(() -> ApiException.notFound("Appointment not found."));
    }

    @Transactional
    public AppointmentRecord createAppointment(CreateAppointmentRequest request) {

        CurrentUser currentUser = requireUser();
        requirePermission(currentUser, "appointments.create");

        log.info("Create appointment request. tenantId={} hospitalId={} patientId={} doctorId={} date={} time={}",
                currentUser.getTenantId(),
                currentUser.getHospitalId(),
                request.patientId(),
                request.doctorId(),
                request.appointmentDate(),
                request.appointmentTime());

        validatePatientDoctorAndSlot(
                currentUser,
                request.patientId(),
                request.doctorId(),
                request.appointmentDate(),
                request.appointmentTime(),
                null
        );

        String appointmentCode = repository.generateNextAppointmentCode(currentUser.getHospitalId());
        LocalTime endTime = request.appointmentTime().plusMinutes(15);

        Long appointmentId = repository.createAppointment(
                currentUser.getTenantId(),
                currentUser.getHospitalId(),
                currentUser.getBranchId(),
                currentUser.getDepartmentId(),
                currentUser.getUserId(),
                appointmentCode,
                request,
                endTime
        );

        repository.saveStatusHistory(
                currentUser.getTenantId(),
                currentUser.getHospitalId(),
                currentUser.getBranchId(),
                appointmentId,
                null,
                "BOOKED",
                "Appointment created.",
                currentUser.getUserId()
        );

        log.info("Appointment created successfully. appointmentId={} appointmentCode={}",
                appointmentId,
                appointmentCode);

        return getAppointment(appointmentId);
    }

    @Transactional
    public AppointmentRecord checkIn(Long appointmentId, StatusActionRequest request) {

        CurrentUser currentUser = requireUser();
        requirePermission(currentUser, "appointments.checkin");

        AppointmentRecord appointment = getAppointment(appointmentId);

        if (!"BOOKED".equals(appointment.status())) {
            throw ApiException.badRequest("Only BOOKED appointment can be checked-in.");
        }

        updateStatusInternal(currentUser, appointment, "CHECKED_IN", safeRemarks(request));

        log.info("Appointment checked-in successfully. appointmentId={}", appointmentId);

        return getAppointment(appointmentId);
    }

    @Transactional
    public AppointmentRecord complete(Long appointmentId, StatusActionRequest request) {

        CurrentUser currentUser = requireUser();
        requirePermission(currentUser, "appointments.update");

        AppointmentRecord appointment = getAppointment(appointmentId);

        if (!"CHECKED_IN".equals(appointment.status())) {
            throw ApiException.badRequest("Only CHECKED_IN appointment can be completed.");
        }

        updateStatusInternal(currentUser, appointment, "COMPLETED", safeRemarks(request));

        log.info("Appointment completed successfully. appointmentId={}", appointmentId);

        return getAppointment(appointmentId);
    }

    @Transactional
    public AppointmentRecord cancel(Long appointmentId, StatusActionRequest request) {

        CurrentUser currentUser = requireUser();
        requirePermission(currentUser, "appointments.cancel");

        AppointmentRecord appointment = getAppointment(appointmentId);

        if ("COMPLETED".equals(appointment.status())) {
            throw ApiException.badRequest("Completed appointment cannot be cancelled.");
        }

        if ("CANCELLED".equals(appointment.status())) {
            throw ApiException.badRequest("Appointment is already cancelled.");
        }

        updateStatusInternal(currentUser, appointment, "CANCELLED", safeRemarks(request));

        log.info("Appointment cancelled successfully. appointmentId={}", appointmentId);

        return getAppointment(appointmentId);
    }

    @Transactional
    public AppointmentRecord reschedule(Long appointmentId, RescheduleRequest request) {

        CurrentUser currentUser = requireUser();
        requirePermission(currentUser, "appointments.update");

        AppointmentRecord appointment = getAppointment(appointmentId);

        if ("COMPLETED".equals(appointment.status())) {
            throw ApiException.badRequest("Completed appointment cannot be rescheduled.");
        }

        validatePatientDoctorAndSlot(
                currentUser,
                appointment.patientId(),
                appointment.doctorId(),
                request.appointmentDate(),
                request.appointmentTime(),
                appointmentId
        );

        LocalTime endTime = request.appointmentTime().plusMinutes(15);

        int updated = repository.reschedule(
                appointmentId,
                currentUser.getTenantId(),
                currentUser.getHospitalId(),
                currentUser.getBranchId(),
                currentUser.getUserId(),
                request,
                endTime
        );

        if (updated == 0) {
            throw ApiException.notFound("Appointment not found.");
        }

        repository.saveStatusHistory(
                currentUser.getTenantId(),
                currentUser.getHospitalId(),
                currentUser.getBranchId(),
                appointmentId,
                appointment.status(),
                "BOOKED",
                "Appointment rescheduled.",
                currentUser.getUserId()
        );

        log.info("Appointment rescheduled successfully. appointmentId={} date={} time={}",
                appointmentId,
                request.appointmentDate(),
                request.appointmentTime());

        return getAppointment(appointmentId);
    }

    public AvailabilityResponse availability(Long doctorId, LocalDate date) {

        CurrentUser currentUser = requireUser();
        requirePermission(currentUser, "appointments.view");

        if (!repository.doctorExists(currentUser.getTenantId(), currentUser.getHospitalId(), doctorId)) {
            throw ApiException.notFound("Doctor not found.");
        }

        List<SlotResponse> bookedSlots = repository.findBookedSlots(
                currentUser.getTenantId(),
                currentUser.getHospitalId(),
                currentUser.getBranchId(),
                doctorId,
                date
        );

        return new AvailabilityResponse(
                doctorId,
                date,
                dayName(date),
                bookedSlots
        );
    }

    private void validatePatientDoctorAndSlot(
            CurrentUser currentUser,
            Long patientId,
            Long doctorId,
            LocalDate date,
            LocalTime time,
            Long excludeAppointmentId
    ) {

        if (!repository.patientExists(currentUser.getTenantId(), currentUser.getHospitalId(), patientId)) {
            throw ApiException.notFound("Patient not found.");
        }

        if (!repository.doctorExists(currentUser.getTenantId(), currentUser.getHospitalId(), doctorId)) {
            throw ApiException.notFound("Doctor not found.");
        }

        String dayOfWeek = dayName(date);

        boolean available = repository.doctorAvailable(
                currentUser.getTenantId(),
                currentUser.getHospitalId(),
                currentUser.getBranchId(),
                doctorId,
                dayOfWeek,
                time
        );

        if (!available) {
            throw ApiException.conflict("Doctor is not available at selected time.");
        }

        boolean booked = repository.slotAlreadyBooked(
                currentUser.getTenantId(),
                currentUser.getHospitalId(),
                currentUser.getBranchId(),
                doctorId,
                date,
                time,
                excludeAppointmentId
        );

        if (booked) {
            throw ApiException.conflict("Selected appointment slot is already booked.");
        }
    }

    private void updateStatusInternal(
            CurrentUser currentUser,
            AppointmentRecord appointment,
            String newStatus,
            String remarks
    ) {

        int updated = repository.updateStatus(
                appointment.id(),
                currentUser.getTenantId(),
                currentUser.getHospitalId(),
                currentUser.getBranchId(),
                currentUser.getUserId(),
                appointment.status(),
                newStatus,
                remarks
        );

        if (updated == 0) {
            throw ApiException.notFound("Appointment not found.");
        }

        repository.saveStatusHistory(
                currentUser.getTenantId(),
                currentUser.getHospitalId(),
                currentUser.getBranchId(),
                appointment.id(),
                appointment.status(),
                newStatus,
                remarks,
                currentUser.getUserId()
        );
    }

    private String dayName(LocalDate date) {
        DayOfWeek day = date.getDayOfWeek();
        return day.name();
    }

    private String safeRemarks(StatusActionRequest request) {
        if (request == null || request.remarks() == null || request.remarks().isBlank()) {
            return "Status updated.";
        }
        return request.remarks();
    }

    private CurrentUser requireUser() {

        CurrentUser currentUser = TenantContext.get();

        if (currentUser == null) {
            throw ApiException.unauthorized("Authentication required.");
        }

        return currentUser;
    }

    private void requirePermission(CurrentUser currentUser, String permission) {

        if (!currentUser.hasPermission(permission)) {
            log.warn("Permission denied. userId={} permission={}",
                    currentUser.getUserId(),
                    permission);

            throw ApiException.forbidden("Permission denied.");
        }
    }

    public record CreateAppointmentRequest(
            @NotNull(message = "Patient id is required.")
            Long patientId,

            @NotNull(message = "Doctor id is required.")
            Long doctorId,

            @NotNull(message = "Appointment date is required.")
            LocalDate appointmentDate,

            @NotNull(message = "Appointment time is required.")
            LocalTime appointmentTime,

            String appointmentType,
            String sourceChannel,
            String payerType,

            @NotBlank(message = "Reason is required.")
            String reason,

            String notes
    ) {
    }

    public record RescheduleRequest(
            @NotNull(message = "Appointment date is required.")
            LocalDate appointmentDate,

            @NotNull(message = "Appointment time is required.")
            LocalTime appointmentTime
    ) {
    }

    public record StatusActionRequest(
            String remarks
    ) {
    }

    public record AvailabilityResponse(
            Long doctorId,
            LocalDate date,
            String dayOfWeek,
            List<SlotResponse> bookedSlots
    ) {
    }
}