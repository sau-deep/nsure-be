package com.nsure.security.invite;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** NS-15: portal invitations. Staff send them; the customer uses one to choose their own password. */
@RestController
public class PortalInviteController {

    private final PortalInviteService invites;

    public PortalInviteController(PortalInviteService invites) {
        this.invites = invites;
    }

    /** Sends the invitation again (the earlier link stops working), or invites an existing customer with {username}. */
    @PostMapping("/portfolio/customers/{ref}/portal-invite")
    public PortalInviteService.InviteView resend(@PathVariable String ref, @RequestBody(required = false) JsonNode body) {
        return invites.resend(ref, body);
    }

    @GetMapping("/portfolio/customers/{ref}/portal-invites")
    public List<Map<String, Object>> history(@PathVariable String ref) {
        return invites.history(ref);
    }

    /** {token}: whether the link still works, and the username it sets up. */
    @PostMapping("/public/portal-invite/check")
    public Map<String, Object> check(@RequestBody(required = false) JsonNode body) {
        return invites.check(body);
    }

    /** {token, password}: the customer's own password; the link then stops working. */
    @PostMapping("/public/portal-invite/accept")
    public Map<String, Object> accept(@RequestBody(required = false) JsonNode body) {
        return invites.accept(body);
    }
}
