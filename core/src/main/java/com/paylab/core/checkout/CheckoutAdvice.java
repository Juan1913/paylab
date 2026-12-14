package com.paylab.core.checkout;

import org.springframework.http.HttpStatus;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;

@ControllerAdvice(basePackages = "com.paylab.core.checkout")
public class CheckoutAdvice {
    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    String any(Exception e, Model m) {
        com.paylab.core.obs.Events.log("checkout_error", "type", e.getClass().getSimpleName());
        m.addAttribute("msg", "No se pudo procesar la solicitud.");
        return "error";
    }
}
