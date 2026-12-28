package com.bank.pos.shared;

import com.bank.pos.shared.DomainExceptions.BadRequestException;
import com.bank.pos.shared.DomainExceptions.ConflictException;
import com.bank.pos.shared.DomainExceptions.NotImplementedBoundaryException;
import com.bank.pos.shared.DomainExceptions.ResourceForbiddenException;
import com.bank.pos.shared.DomainExceptions.ServiceUnavailableException;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BadRequestException.class)
    public ProblemDetail handleBadRequest(BadRequestException ex) {
        return problem(HttpStatus.BAD_REQUEST, "Bad Request", PiiRedactor.sanitizeLog(ex.getMessage()));
    }

    @ExceptionHandler({
            MethodArgumentNotValidException.class,
            ConstraintViolationException.class,
            HttpMessageNotReadableException.class,
            MissingRequestHeaderException.class,
            MethodArgumentTypeMismatchException.class
    })
    public ProblemDetail handleValidation(Exception ex) {
        log.debug("Request validation rejected correlationId={} type={}",
                PiiRedactor.sanitizeLog(CorrelationContext.correlationIdOrDefault()),
                PiiRedactor.sanitizeLog(ex.getClass().getSimpleName()));
        return problem(HttpStatus.BAD_REQUEST, "Bad Request", "Invalid or malformed request payload");
    }

    @ExceptionHandler(AuthenticationException.class)
    public ProblemDetail handleAuthentication(AuthenticationException ex) {
        return problem(HttpStatus.UNAUTHORIZED, "Unauthorized", "Authentication required");
    }

    @ExceptionHandler({ResourceForbiddenException.class, AccessDeniedException.class})
    public ProblemDetail handleForbidden(Exception ex) {
        return problem(HttpStatus.FORBIDDEN, "Forbidden", "Access denied");
    }

    @ExceptionHandler(ConflictException.class)
    public ProblemDetail handleConflict(ConflictException ex) {
        return problem(HttpStatus.CONFLICT, "Conflict", PiiRedactor.sanitizeLog(ex.getMessage()));
    }

    @ExceptionHandler(NotImplementedBoundaryException.class)
    public ProblemDetail handleNotImplemented(NotImplementedBoundaryException ex) {
        return problem(HttpStatus.NOT_IMPLEMENTED, "PENDING_OEM_SDK", PiiRedactor.sanitizeLog(ex.getMessage()));
    }

    @ExceptionHandler(ServiceUnavailableException.class)
    public ProblemDetail handleServiceUnavailable(ServiceUnavailableException ex) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", "Service temporarily unavailable");
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ProblemDetail handleNotFound(NoResourceFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, "Not Found", "Resource not found");
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleUnexpected(Exception ex) {
        log.error("Unhandled internal error correlationId={} type={}",
                PiiRedactor.sanitizeLog(CorrelationContext.correlationIdOrDefault()),
                PiiRedactor.sanitizeLog(ex.getClass().getSimpleName()));
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error",
                "An unexpected internal error occurred");
    }

    private ProblemDetail problem(HttpStatusCode status, String title, String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setTitle(title);
        pd.setProperty("correlationId", CorrelationContext.correlationIdOrDefault());
        return pd;
    }
}
