package com.paylab.core.checkout;

import com.paylab.core.config.Props;
import com.paylab.core.obs.Events;
import com.paylab.core.security.RateLimiter;
import com.paylab.core.security.LabRequestFilter;
import com.paylab.core.session.SessionRow;
import com.paylab.core.util.Crypto;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.util.Optional;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

@Controller
@RequestMapping("/checkout/{id}")
public class CheckoutController {
    private final CheckoutService svc; private final RateLimiter limiter; private final Props props;
    public CheckoutController(CheckoutService s, RateLimiter l, Props p) { svc = s; limiter = l; props = p; }

    private Optional<SessionRow> load(String id, String t) { return svc.authorized(id, t); }
    private String notFound(Model m) { m.addAttribute("msg", "Pagina no disponible."); return "error"; }
    private String csrf(HttpSession ss, String id) { String c = Crypto.id("c_"); ss.setAttribute("csrf:" + id, c); return c; }
    private boolean csrfOk(HttpSession ss, String id, String sent) {
        Object c = ss.getAttribute("csrf:" + id); return c != null && Crypto.ctEquals((String) c, sent);
    }
    private String view(CheckoutService.Outcome o, Model m, String t, String id, HttpSession ss, SessionRow s) {
        m.addAttribute("t", t); m.addAttribute("id", id);
        switch (o.next()) {
            case DONE: return go(o, m);
            case THREEDS: m.addAttribute("msg", o.message()); m.addAttribute("csrf", csrf(ss, id)); return "threeds";
            default: m.addAttribute("msg", o.message()); m.addAttribute("csrf", csrf(ss, id));
                m.addAttribute("amount", s.amount() / 100.0); m.addAttribute("currency", s.currency()); m.addAttribute("reference", s.reference());
                return "checkout";
        }
    }
    /** El estado en la redireccion es informativo: el comercio debe confirmar por API o notificacion. */
    private String go(CheckoutService.Outcome o, Model m) {
        var r = o.redirect();
        if (r.isPost()) { m.addAttribute("rurl", r.url()); m.addAttribute("rparams", r.params()); return "redirect_post"; }
        return "redirect:" + r.toUrl();
    }

    @GetMapping
    String page(@PathVariable String id, @RequestParam(required = false) String t, Model m, HttpServletRequest req, HttpSession ss) {
        var s = load(id, t);
        if (s.isEmpty()) return notFound(m);
        if (!s.get().open() && !s.get().status().equals("THREEDS_REQUIRED")) return go(svc.done(s.get()), m);
        if (s.get().status().equals("THREEDS_REQUIRED")) return "redirect:/checkout/" + id + "/3ds?t=" + t;
        return view(new CheckoutService.Outcome(CheckoutService.Next.FORM_ERROR, null, null), m, t, id, ss, s.get());
    }

    @PostMapping("/pay")
    String pay(@PathVariable String id, @RequestParam(required = false) String t, @RequestParam String pan, @RequestParam String exp,
               @RequestParam String cvv, @RequestParam String name, @RequestParam("_csrf") String csrf,
               Model m, HttpServletRequest req, HttpSession ss) {
        var s = load(id, t);
        if (s.isEmpty()) return notFound(m);
        String ip = LabRequestFilter.clientIp(req);
        if (!limiter.allow("pay:" + ip, props.checkoutPerMin(), 60_000)) {
            Events.log("rate_limited", "scope", "checkout", "session_id", id);
            m.addAttribute("msg", "Demasiados intentos. Espera un momento."); return "error";
        }
        if (!csrfOk(ss, id, csrf)) { Events.log("csrf_rejected", "session_id", id); m.addAttribute("msg", "Solicitud no valida."); return "error"; }
        var o = svc.pay(s.get(), pan, exp, cvv, name, ip, req.getHeader("User-Agent"));
        return view(o, m, t, id, ss, s.get());
    }

    @GetMapping("/3ds")
    String threeDsPage(@PathVariable String id, @RequestParam(required = false) String t, Model m, HttpSession ss) {
        var s = load(id, t);
        if (s.isEmpty()) return notFound(m);
        if (!s.get().status().equals("THREEDS_REQUIRED")) return go(svc.done(s.get()), m);
        return view(new CheckoutService.Outcome(CheckoutService.Next.THREEDS, null, null), m, t, id, ss, s.get());
    }

    @PostMapping("/3ds")
    String threeDs(@PathVariable String id, @RequestParam(required = false) String t, @RequestParam String otp,
                   @RequestParam("_csrf") String csrf, Model m, HttpServletRequest req, HttpSession ss) {
        var s = load(id, t);
        if (s.isEmpty()) return notFound(m);
        String ip = LabRequestFilter.clientIp(req);
        if (!limiter.allow("3ds:" + ip, props.checkoutPerMin(), 60_000)) { Events.log("rate_limited", "scope", "3ds"); m.addAttribute("msg", "Demasiados intentos."); return "error"; }
        if (!csrfOk(ss, id, csrf)) { Events.log("csrf_rejected", "session_id", id); m.addAttribute("msg", "Solicitud no valida."); return "error"; }
        return view(svc.threeDs(s.get(), otp), m, t, id, ss, s.get());
    }

    @PostMapping("/cancel")
    String cancel(@PathVariable String id, @RequestParam(required = false) String t, @RequestParam("_csrf") String csrf,
                  Model m, HttpSession ss) {
        var s = load(id, t);
        if (s.isEmpty()) return notFound(m);
        if (!csrfOk(ss, id, csrf)) { m.addAttribute("msg", "Solicitud no valida."); return "error"; }
        return go(svc.cancelByCustomer(s.get()), m);
    }
}
