package org.financelab.budget;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@ControllerAdvice
class FormBindingErrors {
    // Spring's default warning can include the rejected input.
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<String> invalidValue() {
        return ResponseEntity.badRequest().body("Проверьте значение поля.");
    }
}
