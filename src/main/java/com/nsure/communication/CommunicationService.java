package com.nsure.communication;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.integration.DomainEvent;
import com.nsure.integration.Events;
import com.nsure.portfolio.CustomerAccount;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Communications (SH09B): template versions with maker-checker approval, customer channel preferences, the message
 * log, and the event-driven notifications the {@link CommunicationEventHandler} asks for.
 */
@Service
public class CommunicationService {

    static final String EMAIL = "EMAIL";
    static final String WHATSAPP = "WHATSAPP";
    static final String CUSTOMER = "CUSTOMER";
    static final String INTERMEDIARY = "INTERMEDIARY";
    /** eventType on a message a staff member wrote by hand. */
    static final String SERVICE_MESSAGE = "ServiceMessage";

    static final String SMS = DeliveryRules.SMS;
    static final String LENDER = DeliveryRules.LENDER;
    private static final Set<String> CHANNELS = Set.of(EMAIL, WHATSAPP, SMS);
    private static final Set<String> AUDIENCES = Set.of(CUSTOMER, INTERMEDIARY, LENDER);
    private static final String CHANNEL_CHOICE = "Channel must be EMAIL, WHATSAPP or SMS.";
    private static final Set<String> MESSAGE_STATES = Set.of(CommunicationMessage.QUEUED,
            CommunicationMessage.SUBMITTED, CommunicationMessage.ACCEPTED, CommunicationMessage.DELIVERED,
            CommunicationMessage.FAILED, CommunicationMessage.SUPPRESSED, CommunicationMessage.READ);
    private static final Logger log = LoggerFactory.getLogger(CommunicationService.class);

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final CommunicationDispatcher dispatcher;
    private final EvidenceChain audit;
    private final MessageTrail trail;
    private final DeliveryRules rules;
    private final String portalLink;

    public CommunicationService(EntityManager em, PlatformSecurityContext security,
            CommunicationDispatcher dispatcher, EvidenceChain audit, MessageTrail trail, DeliveryRules rules,
            @Value("${nsure.communications.portal-link:http://127.0.0.1:5180}") String portalLink) {
        this.em = em;
        this.security = security;
        this.dispatcher = dispatcher;
        this.audit = audit;
        this.trail = trail;
        this.rules = rules;
        this.portalLink = portalLink;
    }

    // ── templates ────────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<CommunicationViews.TemplateView> templates() {
        user("READ_COMMUNICATION");
        return em.createQuery("select t from MessageTemplate t order by t.code asc, t.version desc",
                        MessageTemplate.class)
                .getResultList().stream().map(CommunicationViews.TemplateView::of).toList();
    }

    /** Drafts a template; an existing code gets its next version (same event, channel and audience). */
    @Transactional
    public CommunicationViews.TemplateView createTemplate(JsonNode body) {
        AppUser user = user("MANAGE_COMMUNICATION");
        String code = upper(text(body, "code"));
        if (code == null || !code.matches("[A-Z0-9_]{3,40}")) {
            throw new IllegalArgumentException(
                    "Give the template a code of 3 to 40 letters, digits or underscores, e.g. POLICY_ISSUED_EMAIL.");
        }
        List<MessageTemplate> versions = em.createQuery(
                        "select t from MessageTemplate t where t.code = :code order by t.version desc",
                        MessageTemplate.class)
                .setParameter("code", code)
                .getResultList();
        MessageTemplate latest = versions.isEmpty() ? null : versions.get(0);
        String eventType = text(body, "eventType");
        String channel = upper(text(body, "channel"));
        String audience = upper(text(body, "audience"));
        if (latest != null) {
            eventType = same("event type", eventType, latest.getEventType(), code);
            channel = same("channel", channel, latest.getChannel(), code);
            audience = same("audience", audience, latest.getAudience(), code);
        }
        if (eventType == null || !MergeFields.eventTypes().contains(eventType)) {
            throw new IllegalArgumentException("Choose the event the template is for: "
                    + String.join(", ", MergeFields.eventTypes()) + ".");
        }
        if (channel == null || !CHANNELS.contains(channel)) {
            throw new IllegalArgumentException(CHANNEL_CHOICE);
        }
        audience = audience == null ? CUSTOMER : audience;
        if (!AUDIENCES.contains(audience)) {
            throw new IllegalArgumentException("Audience must be CUSTOMER, INTERMEDIARY or LENDER.");
        }
        String purpose = upper(text(body, "purpose"));
        if (purpose != null && MessagePurposes.PROMOTIONAL.contains(purpose)) {
            // NS-SH09B-007: campaigns need their own permission, consent basis and approval, which this release lacks.
            throw new IllegalArgumentException("Templates are for service notices about a policy, claim or case. "
                    + "Promotional campaigns need a separate permission, marketing consent and approval, and are not "
                    + "available.");
        }
        String subject = text(body, "subject");
        String content = text(body, "body");
        validateContent(channel, subject, content);
        MessageTemplate template = new MessageTemplate(code, eventType, channel, audience,
                latest == null ? 1 : latest.getVersion() + 1, subject, content, user.getUsername());
        // NS-SH09B-002: the language the template is written in.
        String language = text(body, "language");
        if (language != null && !language.matches("[a-zA-Z]{2,3}(-[A-Za-z]{2})?")) {
            throw new IllegalArgumentException("language is an ISO code such as en or tn.");
        }
        template.setLanguage(language == null ? "en" : language.toLowerCase(Locale.ROOT));
        em.persist(template);
        audit.record(user.getUsername(), "Template drafted", "Message template",
                template.getCode() + " v" + template.getVersion(), template.getEventType() + " · " + template.getChannel()
                        + " · " + template.getAudience());
        return CommunicationViews.TemplateView.of(template);
    }

    /**
     * The template designer's preview: {eventType, audience, subject, body} rendered with sample values, with the
     * merge fields the audience may use and any it may not. Nothing is saved.
     */
    @Transactional(readOnly = true)
    public CommunicationViews.TemplatePreview preview(JsonNode body) {
        AppUser user = security.authenticatedUser();
        if (!user.hasPermissionTo("MANAGE_COMMUNICATION") && !user.hasPermissionTo("APPROVE_TEMPLATE")) {
            throw new NoAuthorizationException("User has no authority to design message templates");
        }
        String eventType = text(body, "eventType");
        if (eventType == null || !MergeFields.eventTypes().contains(eventType)) {
            throw new IllegalArgumentException("Choose the event the template is for: "
                    + String.join(", ", MergeFields.eventTypes()) + ".");
        }
        String audience = upper(text(body, "audience"));
        audience = audience == null ? CUSTOMER : audience;
        String subject = text(body, "subject");
        String content = text(body, "body");
        return new CommunicationViews.TemplatePreview(MergeFields.render(subject, MergeFields::sample),
                MergeFields.render(content, MergeFields::sample), MergeFields.placeholders(subject, content),
                MergeFields.known(eventType, audience), MergeFields.unknownFor(eventType, audience, subject, content),
                MessagePurposes.of(eventType));
    }

    /**
     * Checker step: another user approves, and the previously approved version of the code is retired. Nobody
     * approves a version they drafted, the administrator included (Nsure Life NS-UX-004).
     */
    @Transactional
    public CommunicationViews.TemplateView approveTemplate(Long id) {
        AppUser user = user("APPROVE_TEMPLATE");
        MessageTemplate template = template(id);
        if (!MessageTemplate.DRAFT.equals(template.getStatus())) {
            throw new IllegalArgumentException("Only a draft can be approved; " + template.getCode() + " v"
                    + template.getVersion() + " is " + template.getStatus() + ".");
        }
        if (template.getCreatedBy().equalsIgnoreCase(user.getUsername())) {
            throw new NoAuthorizationException(
                    "You drafted this template version, so another user must approve it (maker-checker).");
        }
        List<String> unknown = MergeFields.unknownFor(template.getEventType(), template.getAudience(),
                template.getSubject(), template.getBody());
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("Unknown merge field " + braces(unknown) + " for "
                    + template.getEventType() + (INTERMEDIARY.equals(template.getAudience()) ? " to an intermediary"
                            : LENDER.equals(template.getAudience()) ? " to a lender" : "")
                    + ". Use only: " + braces(MergeFields.known(template.getEventType(), template.getAudience())) + ".");
        }
        em.createQuery("select t from MessageTemplate t where t.code = :code and t.status = :approved",
                        MessageTemplate.class)
                .setParameter("code", template.getCode())
                .setParameter("approved", MessageTemplate.APPROVED)
                .getResultList()
                .forEach(MessageTemplate::retire);
        template.approve(user.getUsername());
        audit.record(user.getUsername(), "Template approved", "Message template",
                template.getCode() + " v" + template.getVersion(), "Drafted by " + template.getCreatedBy());
        return CommunicationViews.TemplateView.of(template);
    }

    /**
     * D-22, first step of withdrawing an approved version without a replacement: {reason}. The version keeps being used
     * until another holder of APPROVE_TEMPLATE confirms, as with any approval of template content.
     */
    @Transactional
    public CommunicationViews.TemplateView requestWithdrawal(Long id, JsonNode body) {
        AppUser user = security.authenticatedUser();
        if (!user.hasPermissionTo("MANAGE_COMMUNICATION") && !user.hasPermissionTo("APPROVE_TEMPLATE")) {
            throw new NoAuthorizationException("User has no authority to withdraw message templates");
        }
        MessageTemplate template = template(id);
        if (!MessageTemplate.APPROVED.equals(template.getStatus())) {
            throw new IllegalArgumentException("Only an approved template can be withdrawn; " + template.getCode() + " v"
                    + template.getVersion() + " is " + template.getStatus() + ".");
        }
        if (template.isWithdrawalPending()) {
            throw new ConflictException(template.getCode() + " v" + template.getVersion()
                    + " already has a withdrawal waiting for approval, asked by " + template.getWithdrawalRequestedBy()
                    + ".");
        }
        String reason = text(body, "reason");
        if (reason == null || reason.length() < 10 || reason.length() > 500) {
            throw new IllegalArgumentException("Give the reason for withdrawing the template (10 to 500 characters).");
        }
        template.requestWithdrawal(user.getUsername(), reason);
        audit.record(user.getUsername(), "Template withdrawal requested", "Message template",
                template.getCode() + " v" + template.getVersion(), reason);
        return CommunicationViews.TemplateView.of(template);
    }

    /** D-22, second step: someone other than the requester confirms; no new message uses the version from now on. */
    @Transactional
    public CommunicationViews.TemplateView approveWithdrawal(Long id) {
        AppUser user = user("APPROVE_TEMPLATE");
        MessageTemplate template = pendingWithdrawal(id);
        if (template.getWithdrawalRequestedBy().equalsIgnoreCase(user.getUsername())) {
            throw new NoAuthorizationException(
                    "You asked for this withdrawal, so another user must approve it (maker-checker).");
        }
        template.withdraw(user.getUsername());
        audit.record(user.getUsername(), "Template withdrawn", "Message template",
                template.getCode() + " v" + template.getVersion(),
                "Asked by " + template.getWithdrawalRequestedBy() + ": " + template.getWithdrawalReason());
        return CommunicationViews.TemplateView.of(template);
    }

    /** D-22: the withdrawal is declined and the version stays approved. */
    @Transactional
    public CommunicationViews.TemplateView declineWithdrawal(Long id) {
        AppUser user = user("APPROVE_TEMPLATE");
        MessageTemplate template = pendingWithdrawal(id);
        String asked = template.getWithdrawalRequestedBy() + ": " + template.getWithdrawalReason();
        template.declineWithdrawal();
        audit.record(user.getUsername(), "Template withdrawal declined", "Message template",
                template.getCode() + " v" + template.getVersion(), "Asked by " + asked);
        return CommunicationViews.TemplateView.of(template);
    }

    private MessageTemplate pendingWithdrawal(Long id) {
        MessageTemplate template = template(id);
        if (!template.isWithdrawalPending()) {
            throw new ConflictException(template.getCode() + " v" + template.getVersion()
                    + " has no withdrawal waiting for approval.");
        }
        return template;
    }

    private MessageTemplate template(Long id) {
        MessageTemplate template = em.find(MessageTemplate.class, id);
        if (template == null) {
            throw new NotFoundException("Template " + id + " not found");
        }
        return template;
    }

    // ── messages ─────────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<CommunicationViews.MessageView> messages(String status) {
        user("READ_COMMUNICATION");
        String state = upper(status);
        if (state != null && !MESSAGE_STATES.contains(state)) {
            throw new IllegalArgumentException("Unknown message status " + status + ".");
        }
        var query = em.createQuery("select m from CommunicationMessage m"
                + (state == null ? "" : " where m.status = :status") + " order by m.id desc",
                CommunicationMessage.class);
        if (state != null) {
            query.setParameter("status", state);
        }
        return query.setMaxResults(500)
                .getResultList().stream().map(CommunicationViews.MessageView::of).toList();
    }

    /** One message with its trail: every state, the provider's reports and the staff actions (NS-SH09B-007). */
    @Transactional(readOnly = true)
    public CommunicationViews.MessageDetailView message(Long id) {
        user("READ_COMMUNICATION");
        CommunicationMessage message = messageById(id);
        return new CommunicationViews.MessageDetailView(CommunicationViews.MessageView.of(message),
                trail.of(message.getId()));
    }

    /** {release?}: takes a failed message to work it, or gives it back to the queue (SH09B failed-message queue). */
    @Transactional
    public CommunicationViews.MessageView own(Long id, JsonNode body) {
        AppUser user = user("MANAGE_COMMUNICATION");
        CommunicationMessage message = messageById(id);
        boolean release = body != null && body.path("release").asBoolean(false);
        if (release) {
            if (message.getOwner() == null) {
                throw new ConflictException(message.getRef() + " has no owner.");
            }
            String previous = message.getOwner();
            message.own(null);
            trail.noted(message, "Given back to the queue (was " + previous + ")", user.getUsername());
        } else {
            if (!CommunicationMessage.FAILED.equals(message.getStatus())) {
                throw new IllegalArgumentException("Only a message in the failed queue is taken; " + message.getRef()
                        + " is " + message.getStatus() + ".");
            }
            if (message.getOwner() != null && !message.getOwner().equalsIgnoreCase(user.getUsername())) {
                throw new ConflictException(message.getRef() + " is already being worked by " + message.getOwner() + ".");
            }
            message.own(user.getUsername());
            trail.noted(message, "Taken by " + user.getUsername(), user.getUsername());
        }
        return CommunicationViews.MessageView.of(message);
    }

    private CommunicationMessage messageById(Long id) {
        CommunicationMessage message = em.find(CommunicationMessage.class, id);
        if (message == null) {
            throw new NotFoundException("Message " + id + " not found");
        }
        return message;
    }

    /** A service message written by staff; consent and opt-out apply exactly as for event messages. */
    @Transactional
    public CommunicationViews.MessageView sendManual(JsonNode body) {
        AppUser user = user("MANAGE_COMMUNICATION");
        CustomerAccount customer = customerByRef(text(body, "customerRef"));
        String channel = upper(text(body, "channel"));
        channel = channel == null ? EMAIL : channel;
        if (!CHANNELS.contains(channel)) {
            throw new IllegalArgumentException(CHANNEL_CHOICE);
        }
        String subject = text(body, "subject");
        String content = text(body, "body");
        validateContent(channel, subject, content);
        // Consent first (AT-SH09B-02): an opted-out or not-opted-in channel is recorded as SUPPRESSED with the reason,
        // whatever else would have stopped the send, so the opt-out is visible in the log (D-23).
        DeliveryRules.Route route = rules.route(customer, channel, MessagePurposes.of(SERVICE_MESSAGE));
        if (route.reason() == null && WHATSAPP.equals(channel)) {
            // Blueprint §5 / WhatsApp Business policy: a free-form message only within 24 hours of the customer's last
            // WhatsApp message; outside that window only approved templates are sent.
            java.time.LocalDateTime last = lastInbound(customer.getRef(), WHATSAPP);
            if (last == null || last.isBefore(java.time.LocalDateTime.now().minusHours(24))) {
                throw new IllegalArgumentException("A free-form WhatsApp message can only be sent within 24 hours of "
                        + customer.getName() + "'s last WhatsApp message. Use Email, or an approved template.");
            }
        }
        // SH09B: a reply on a service case joins that case's conversation.
        String caseRef = upper(text(body, "caseRef"));
        if (caseRef != null) {
            String owner = em.createQuery("select c.customerRef from ServiceCase c where c.ref = :ref", String.class)
                    .setParameter("ref", caseRef).getResultStream().findFirst().orElse(null);
            if (owner == null || !owner.equals(customer.getRef())) {
                throw new IllegalArgumentException("Service case " + caseRef + " is not " + customer.getName() + "'s.");
            }
        }
        CommunicationMessage message = new CommunicationMessage("manual:" + UUID.randomUUID(), null,
                SERVICE_MESSAGE, caseRef != null ? caseRef : customer.getRef(), customer.getRef(), customer.getName(),
                channel, user.getUsername());
        message.content(null, null, subject, content);
        message.recipient(CUSTOMER, "Customer " + customer.getRef() + " chosen by " + user.getUsername()
                + " for a service message" + (caseRef == null ? "" : " on case " + caseRef),
                MessagePurposes.of(SERVICE_MESSAGE));
        if (route.reason() == null) {
            message.queue(route.contact());
        } else {
            message.suppress(route.contact(), route.reason());
        }
        save(message);
        trail.requested(message, user.getUsername(), null);
        audit.record(user.getUsername(), "Service message written", "Message", message.getRef(),
                label(channel) + " to " + customer.getRef() + " · " + message.getStatus());
        return CommunicationViews.MessageView.of(message);
    }

    /** Puts a message from the failed queue back in the send queue with a fresh set of attempts. */
    @Transactional
    public CommunicationViews.MessageView retry(Long id) {
        AppUser user = user("MANAGE_COMMUNICATION");
        CommunicationMessage message = messageById(id);
        if (!CommunicationMessage.FAILED.equals(message.getStatus())) {
            throw new IllegalArgumentException("Only a failed message can be retried; " + message.getRef() + " is "
                    + message.getStatus() + ".");
        }
        String error = message.getLastError();
        message.retry();
        trail.changed(message, "Queued again by " + user.getUsername() + " after: " + error, MessageEvent.STAFF, null,
                user.getUsername());
        audit.record(user.getUsername(), "Message retried", "Message", message.getRef(), error);
        return CommunicationViews.MessageView.of(message);
    }

    /** Sends every queued message now (the timer does the same in the background). */
    public CommunicationViews.DispatchView dispatchNow() {
        user("MANAGE_COMMUNICATION");
        return dispatcher.dispatch();
    }

    // ── preferences ──────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public CommunicationViews.CustomerPreferencesView preferences(String customerRef) {
        user("READ_COMMUNICATION");
        return preferencesOf(customerByRef(customerRef));
    }

    @Transactional
    public CommunicationViews.CustomerPreferencesView setPreference(String customerRef, JsonNode body) {
        AppUser user = user("MANAGE_COMMUNICATION");
        return applyPreference(customerByRef(customerRef), body, user.getUsername(), "STAFF");
    }

    // ── the customer's own choices (spec 04 customer workspace: manage preferences) ─────────────────────

    /** The signed-in customer's channel and purpose choices. */
    @Transactional(readOnly = true)
    public CommunicationViews.CustomerPreferencesView ownPreferences(CustomerAccount me) {
        return preferencesOf(customerByRef(me.getRef()));
    }

    /**
     * {channel, status}: the customer changes a channel themselves. A WhatsApp or SMS opt-in uses the mobile verified at
     * onboarding (a different number goes through a contact change), recorded with the portal as consent source.
     */
    @Transactional
    public CommunicationViews.CustomerPreferencesView setOwnPreference(CustomerAccount me, JsonNode body) {
        CustomerAccount customer = customerByRef(me.getRef());
        com.fasterxml.jackson.databind.node.ObjectNode choice = com.fasterxml.jackson.databind.node.JsonNodeFactory
                .instance.objectNode();
        choice.put("channel", text(body, "channel"));
        choice.put("status", text(body, "status"));
        String channel = upper(text(body, "channel"));
        if (WHATSAPP.equals(channel) || SMS.equals(channel)) {
            choice.put("contact", customer.getPhone());
        }
        choice.put("evidence", "Chosen by the customer in the portal on " + com.nsure.common.BusinessTime.today());
        return applyPreference(customer, choice, security.authenticatedUser().getUsername(), "PORTAL");
    }

    /** {purpose, channel, status}: the customer's own purpose choice (marketing opt-in with the portal as evidence). */
    @Transactional
    public CommunicationViews.CustomerPreferencesView chooseOwnPurpose(CustomerAccount me, JsonNode body) {
        CustomerAccount customer = customerByRef(me.getRef());
        String actor = security.authenticatedUser().getUsername();
        rules.choose(customer, upper(text(body, "purpose")), upper(text(body, "channel")), upper(text(body, "status")),
                "PORTAL", "Recorded by the customer in the portal on " + java.time.LocalDateTime.now().withNano(0)
                        + " (" + actor + ")", actor);
        return preferencesOf(customer);
    }

    private CommunicationViews.CustomerPreferencesView applyPreference(CustomerAccount customer, JsonNode body,
            String actorName, String defaultSource) {
        String channel = upper(text(body, "channel"));
        if (channel == null || !CHANNELS.contains(channel)) {
            throw new IllegalArgumentException(CHANNEL_CHOICE);
        }
        String status = upper(text(body, "status"));
        if (!ChannelPreference.OPTED_IN.equals(status) && !ChannelPreference.OPTED_OUT.equals(status)) {
            throw new IllegalArgumentException("Status must be OPTED_IN or OPTED_OUT.");
        }
        ChannelPreference preference = preference(customer.getRef(), channel);
        String contact = text(body, "contact");
        if (contact == null && preference != null) {
            contact = preference.getContact();
        }
        if (contact == null && EMAIL.equals(channel)) {
            contact = blankToNull(customer.getEmail());
        }
        if (contact != null && contact.length() > 150) {
            throw new IllegalArgumentException("Keep the contact to 150 characters.");
        }
        if (contact != null && EMAIL.equals(channel) && !contact.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) {
            throw new IllegalArgumentException("Enter a valid email address.");
        }
        if (contact == null && SMS.equals(channel)) {
            contact = blankToNull(customer.getPhone());
        }
        if (contact != null && !EMAIL.equals(channel) && digits(contact).length() < 7) {
            throw new IllegalArgumentException("Enter a valid " + label(channel) + " mobile number.");
        }
        if (ChannelPreference.OPTED_IN.equals(status) && contact == null) {
            throw new IllegalArgumentException("Give the " + label(channel) + " contact to opt the customer in.");
        }
        boolean verified = contact != null && (EMAIL.equals(channel)
                ? contact.equalsIgnoreCase(String.valueOf(customer.getEmail()))
                : digits(contact).equals(digits(customer.getPhone())));
        String before = preference == null ? "not set" : preference.getStatus();
        if (preference == null) {
            preference = new ChannelPreference(customer.getRef(), channel);
            preference.set(status, contact, verified, actorName);
            em.persist(preference);
        } else {
            preference.set(status, contact, verified, actorName);
        }
        // NS-SH01-005 / NS-SH01-006: every choice is kept with how it was given, as verification and consent history.
        String source = upper(text(body, "consentSource"));
        String evidence = text(body, "evidence");
        if (evidence != null && evidence.length() > 300) {
            throw new IllegalArgumentException("Keep the evidence to 300 characters.");
        }
        rules.history(customer.getRef(), channel, null, preference == null ? null : before, status, contact, verified,
                source == null ? defaultSource : source, evidence, actorName);
        audit.record(actorName, "Channel preference changed", "Customer", customer.getRef(),
                label(channel) + ": " + before + " -> " + status + (verified ? " (verified contact)" : ""));
        return preferencesOf(customer);
    }

    /**
     * {purpose, channel (EMAIL | WHATSAPP | SMS | ALL), status, consentSource, evidence}: a customer's choice for one
     * purpose (AT-SH09B-02, NS-SH01-006). Marketing is opt-in with consent evidence; a contractual notice cannot be
     * stopped, only routed.
     */
    @Transactional
    public CommunicationViews.CustomerPreferencesView choosePurpose(String customerRef, JsonNode body) {
        AppUser user = user("MANAGE_COMMUNICATION");
        CustomerAccount customer = customerByRef(customerRef);
        rules.choose(customer, upper(text(body, "purpose")), upper(text(body, "channel")), upper(text(body, "status")),
                upper(text(body, "consentSource")), text(body, "evidence"), user.getUsername());
        return preferencesOf(customer);
    }

    /** Every channel and purpose choice of the customer, newest first (verification and consent history). */
    @Transactional(readOnly = true)
    public List<java.util.Map<String, Object>> preferenceHistory(String customerRef) {
        user("READ_COMMUNICATION");
        return rules.historyOf(customerByRef(customerRef).getRef());
    }

    // ── delivery rules (NS-SH09B-001, AT-SH09B-02) ───────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public java.util.Map<String, Object> deliveryRules() {
        user("READ_COMMUNICATION");
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("purposes", rules.purposes());
        out.put("recipients", rules.recipients());
        out.put("events", MergeFields.eventTypes());
        out.put("roles", DeliveryRules.ROLES);
        out.put("fallbackChannels", List.of(EMAIL, SMS));
        return out;
    }

    /** {fallbackChannels: [..], customerMayOptOut, reason}. */
    @Transactional
    public DeliveryRules.PurposeRule savePurposeRule(String purpose, JsonNode body) {
        AppUser user = user("MANAGE_COMMUNICATION");
        List<String> fallback = null;
        if (body != null && body.has("fallbackChannels")) {
            fallback = new ArrayList<>();
            for (JsonNode c : body.get("fallbackChannels")) {
                String channel = upper(c.asText().trim());
                if (!channel.isEmpty() && !fallback.contains(channel)) {
                    fallback.add(channel);
                }
            }
        }
        Boolean optOut = body != null && body.hasNonNull("customerMayOptOut") ? body.get("customerMayOptOut").asBoolean()
                : null;
        return rules.savePurpose(upper(purpose), fallback, optOut, text(body, "reason"), user.getUsername());
    }

    /** {eventType, recipientRole, enabled, reason}: one cell of the event-to-recipient matrix. */
    @Transactional
    public DeliveryRules.RecipientRule saveRecipientRule(JsonNode body) {
        AppUser user = user("MANAGE_COMMUNICATION");
        return rules.saveRecipient(text(body, "eventType"), upper(text(body, "recipientRole")),
                body != null && body.path("enabled").asBoolean(false), text(body, "reason"), user.getUsername());
    }

    /** BP-COMMS: sends a WhatsApp template version to the WhatsApp provider for its approval. */
    @Transactional
    public CommunicationViews.TemplateView submitToProvider(Long id) {
        AppUser user = user("MANAGE_COMMUNICATION");
        MessageTemplate template = template(id);
        if (!WHATSAPP.equals(template.getChannel())) {
            throw new IllegalArgumentException("Only WhatsApp templates need the provider's approval.");
        }
        if (!MessageTemplate.DRAFT.equals(template.getStatus()) && !MessageTemplate.APPROVED.equals(template.getStatus())) {
            throw new IllegalArgumentException(template.getCode() + " v" + template.getVersion() + " is "
                    + template.getStatus() + " and is no longer used.");
        }
        if (Set.of(MessageTemplate.PROVIDER_SUBMITTED, MessageTemplate.PROVIDER_APPROVED)
                .contains(template.getProviderStatus())) {
            throw new IllegalArgumentException(template.getCode() + " v" + template.getVersion() + " is already "
                    + template.getProviderStatus().toLowerCase(Locale.ROOT) + " at the provider.");
        }
        template.submitToProvider(user.getUsername());
        audit.record(user.getUsername(), "Template sent for provider approval", "Message template",
                template.getCode() + " v" + template.getVersion(), "WhatsApp provider");
        return CommunicationViews.TemplateView.of(template);
    }

    // ── event notifications ──────────────────────────────────────────────────────────────────────────

    /**
     * One message per approved template of the event type (AT-SH09B-01): customer templates go to the customer the
     * event names; intermediary templates go to the authorised agent servicing the policy, if there is one, and show
     * only references (MergeFields). Idempotent: the dedup key (event + recipient + purpose + template version) already
     * present means the event was handled. A recipient who cannot be messaged gets a SUPPRESSED message with the reason;
     * nothing is dropped silently. Each message records why its recipient was chosen (NS-SH09B-007).
     */
    /** NS-SH09B-002: the customer's preferred language for messages; en when none is recorded. */
    public String preferredLanguage(String customerRef) {
        List<?> rows = em.createNativeQuery("select language from com_language_preference where customer_ref = ?")
                .setParameter(1, customerRef).getResultList();
        return rows.isEmpty() || rows.get(0) == null ? "en" : rows.get(0).toString();
    }

    /** {language}: records the customer's preferred language for messages. */
    @Transactional
    public java.util.Map<String, Object> setPreferredLanguage(String customerRef, JsonNode body) {
        AppUser user = security.authenticatedUser();
        String language = text(body, "language");
        if (language == null || !language.matches("[a-zA-Z]{2,3}(-[A-Za-z]{2})?")) {
            throw new IllegalArgumentException("language is an ISO code such as en or tn.");
        }
        em.createNativeQuery("delete from com_language_preference where customer_ref = ?").setParameter(1, customerRef)
                .executeUpdate();
        em.createNativeQuery("insert into com_language_preference (customer_ref, language, updated_by, updated_at)"
                        + " values (?, ?, ?, ?)").setParameter(1, customerRef)
                .setParameter(2, language.toLowerCase(Locale.ROOT)).setParameter(3, user.getUsername())
                .setParameter(4, java.time.LocalDateTime.now()).executeUpdate();
        audit.record(user.getUsername(), "Message language set", "Customer", customerRef, language);
        return java.util.Map.of("customerRef", customerRef, "language", language.toLowerCase(Locale.ROOT));
    }

    @Transactional
    public int notifyFor(DomainEvent event) {
        List<MessageTemplate> templates = em.createQuery(
                        "select t from MessageTemplate t where t.eventType = :type and t.status = :approved"
                                + " order by t.code asc", MessageTemplate.class)
                .setParameter("type", event.eventType())
                .setParameter("approved", MessageTemplate.APPROVED)
                .getResultList();
        if (templates.isEmpty()) {
            return 0;
        }
        int created = 0;
        Recipient customer = null;
        Recipient agent = null;
        Recipient lender = null;
        List<CommunicationMessage> suppressedForCustomer = new ArrayList<>();
        for (MessageTemplate template : templates) {
            // NS-SH09B-001: the event-to-recipient matrix decides which roles this event messages.
            if (!rules.sends(event.eventType(), template.getAudience())) {
                continue;
            }
            String purpose = rules.purposeOf(event.eventType(), template.getAudience());
            Recipient to;
            if (INTERMEDIARY.equals(template.getAudience())) {
                agent = agent != null ? agent : intermediaryFor(event);
                to = agent;
            } else if (LENDER.equals(template.getAudience())) {
                lender = lender != null ? lender : lenderFor(event);
                to = lender;
            } else {
                customer = customer != null ? customer : customerFor(event);
                to = customer;
            }
            if (to.key() == null) {
                continue; // an intermediary template on a policy no intermediary services: nobody to message
            }
            // NS-SH09B-002: where the same message exists in several languages, the recipient's preferred language is
            // sent (English when they have none or it is not available); only one language version goes out.
            Set<String> languages = new java.util.TreeSet<>();
            for (MessageTemplate t : templates) {
                if (t.getEventType().equals(template.getEventType()) && t.getAudience().equals(template.getAudience())
                        && t.getChannel().equals(template.getChannel())) {
                    languages.add(t.getLanguage());
                }
            }
            if (languages.size() > 1) {
                String wanted = to.customer() == null ? "en" : preferredLanguage(to.customer().getRef());
                String pick = languages.contains(wanted) ? wanted : languages.contains("en") ? "en"
                        : languages.iterator().next();
                if (!pick.equals(template.getLanguage())) {
                    continue;
                }
            }
            String dedupKey = event.eventId() + ":" + to.key() + ":" + purpose + ":" + template.getCode() + ":v"
                    + template.getVersion();
            // Messages created before the purpose joined the key carry the older key: a replay must not repeat them.
            String earlierKey = event.eventId() + ":" + to.key() + ":" + template.getCode() + ":v" + template.getVersion();
            Long existing = em.createQuery(
                            "select count(m) from CommunicationMessage m where m.dedupKey in :keys", Long.class)
                    .setParameter("keys", List.of(dedupKey, earlierKey)).getSingleResult();
            if (existing > 0) {
                continue;
            }
            CommunicationMessage message = new CommunicationMessage(dedupKey, event.eventId(), event.eventType(),
                    event.aggregateRef(), to.customer() == null ? null : to.customer().getRef(), to.name(),
                    template.getChannel(), "system");
            Recipient recipient = to;
            java.util.function.Function<String, String> values = field -> recipient.value(field, event, portalLink);
            message.content(template.getCode(), template.getVersion(),
                    MergeFields.render(template.getSubject(), values), MergeFields.render(template.getBody(), values));
            message.recipient(template.getAudience(), to.basis(), purpose);
            if (to.unavailable() != null) {
                message.suppress(to.contact(template.getChannel()), to.unavailable());
            } else if (!template.providerAllows()) {
                // BP-COMMS: a WhatsApp template is used only once the WhatsApp provider has approved it.
                message.suppress(to.customer() == null ? to.contact(template.getChannel()) : null, "WhatsApp template "
                        + template.getCode() + " v" + template.getVersion() + " is not approved by the WhatsApp provider ("
                        + template.getProviderStatus().toLowerCase(Locale.ROOT).replace('_', ' ') + ").");
            } else if (to.customer() != null) {
                route(message, to.customer(), template.getChannel(), purpose);
            } else {
                String contact = to.contact(template.getChannel());
                if (contact == null) {
                    message.suppress(null, "No " + (EMAIL.equals(template.getChannel()) ? "email address" : "mobile number")
                            + " on file for " + (to.lender() ? "lender " : "intermediary ") + to.key() + ".");
                } else {
                    message.queue(contact);
                }
            }
            save(message);
            trail.requested(message, "system", event.correlationId());
            if (CommunicationMessage.SUPPRESSED.equals(message.getStatus())) {
                log.info("Message {} for event {} suppressed", message.getRef(), event.eventId());
                if (to.customer() != null) {
                    suppressedForCustomer.add(message);
                }
            }
            created++;
        }
        // AT-SH09B-02: once every template of the event is handled, a customer not reached may get a fallback.
        for (CommunicationMessage message : suppressedForCustomer) {
            if (rules.fallback(message) != null) {
                created++;
            }
        }
        return created;
    }

    /** Customer records a portal deep link may open: policies, claims, applications and service cases. */
    private static final java.util.regex.Pattern LINKABLE = java.util.regex.Pattern.compile("^(POL|CLM|APP|SR|CMP)-[A-Z0-9-]+$");

    /**
     * NS-SH09B-003, NS-UX-005: a customer's portal link opens the record the message is about ({@code ?open=REF}),
     * after the customer signs in; the portal shows it only if it is theirs. It carries a reference only, never
     * evidence or a token, so a forwarded message discloses nothing. Without a linkable record it is the portal home.
     */
    static String recordLink(String portalLink, DomainEvent event) {
        String base = portalLink == null ? "" : portalLink.replaceAll("/+$", "");
        for (String candidate : java.util.Arrays.asList(event.aggregateRef(), event.text("claimRef"),
                event.text("policyRef"), event.text("caseRef"), event.text("applicationRef"))) {
            if (candidate != null && LINKABLE.matcher(candidate.trim()).matches()) {
                return base + "/?open=" + candidate.trim();
            }
        }
        return portalLink;
    }

    /**
     * Who a message goes to: {@code key} (customer or intermediary reference, UNRESOLVED, or null for nobody), a
     * customer record to route by preference, or an intermediary's contacts; {@code unavailable} suppresses with a reason.
     */
    private record Recipient(String key, String name, CustomerAccount customer, String email, String mobile,
            String basis, String unavailable, String intermediaryName, boolean lender) {

        Recipient(String key, String name, CustomerAccount customer, String email, String mobile, String basis,
                String unavailable, String intermediaryName) {
            this(key, name, customer, email, mobile, basis, unavailable, intermediaryName, false);
        }

        String contact(String channel) {
            return EMAIL.equals(channel) ? blankToNull(email) : blankToNull(mobile);
        }

        String value(String field, DomainEvent event, String portalLink) {
            if (lender) {
                // A lender gets references only (MergeFields), never the borrower's health or claim detail.
                return switch (field) {
                    case MergeFields.LENDER_NAME -> name;
                    case MergeFields.PORTAL_LINK -> portalLink;
                    default -> MergeFields.known(event.eventType(), LENDER).contains(field) ? event.text(field) : "";
                };
            }
            if (intermediaryName != null) {
                // An intermediary never gets a field outside MergeFields' safe list, even if one slipped into a template.
                return switch (field) {
                    case MergeFields.INTERMEDIARY_REF -> key;
                    case MergeFields.INTERMEDIARY_NAME -> intermediaryName;
                    case MergeFields.PORTAL_LINK -> portalLink;
                    default -> MergeFields.known(event.eventType(), INTERMEDIARY).contains(field) ? event.text(field) : "";
                };
            }
            return switch (field) {
                case MergeFields.CUSTOMER_REF -> customer == null ? "" : customer.getRef();
                case MergeFields.PORTAL_LINK -> recordLink(portalLink, event);
                case "customerName" -> event.text(field) != null || customer == null ? event.text(field)
                        : customer.getName();
                default -> event.text(field);
            };
        }
    }

    /** The customer the event names: by reference, else by a unique name; ambiguity or no match suppresses. */
    private Recipient customerFor(DomainEvent event) {
        String name = event.text("customerName");
        String ref = event.text("customerRef");
        CustomerAccount customer = null;
        if (ref != null) {
            customer = em.createQuery("select c from CustomerAccount c where c.ref = :ref", CustomerAccount.class)
                    .setParameter("ref", ref).getResultStream().findFirst().orElse(null);
        }
        String basis = "Customer named on " + event.eventType() + " for " + event.aggregateRef();
        if (customer != null) {
            return new Recipient(customer.getRef(), customer.getName(), customer, null, null,
                    basis + " (customer reference " + customer.getRef() + ")", null, null);
        }
        List<CustomerAccount> named = name == null ? List.of() : em.createQuery(
                        "select c from CustomerAccount c where c.name = :name order by c.id asc", CustomerAccount.class)
                .setParameter("name", name).getResultList();
        if (named.size() == 1) {
            customer = named.get(0);
            return new Recipient(customer.getRef(), customer.getName(), customer, null, null,
                    basis + " (the only customer named " + name + ": " + customer.getRef() + ")", null, null);
        }
        String reason = named.isEmpty() ? "No customer record matches " + (name == null ? "the event" : name) + "."
                : named.size() + " customers are named " + name + "; the recipient is ambiguous, so nothing was sent.";
        return new Recipient("UNRESOLVED", name, null, null, null, basis + " (not resolved)", reason, null);
    }

    /**
     * The intermediary servicing the event's policy (AT-SH09B-01): the open policy assignment, else the one who sold
     * the application. Only an ACTIVE intermediary with a current appointment is messaged; any other is suppressed
     * with the reason. Null key when no intermediary services the policy.
     */
    private Recipient intermediaryFor(DomainEvent event) {
        String policyRef = event.text("policyRef");
        String named = event.text("intermediaryRef");
        Recipient nobody = new Recipient(null, null, null, null, null, null, null, null);
        if (policyRef == null && named == null) {
            return nobody;
        }
        String basis;
        List<?> rows;
        if (named != null) {
            // The event names its intermediary (e.g. a commission statement): that one, nobody else.
            basis = "Intermediary named on " + event.eventType() + " " + event.aggregateRef();
            rows = em.createNativeQuery("select i.record_ref, i.name, i.status, i.appointment_expiry, i.email, i.mobile"
                    + " from dist_intermediary i where i.record_ref = ?1").setParameter(1, named).getResultList();
        } else {
            basis = "Intermediary servicing policy " + policyRef + " (open assignment)";
            rows = em.createNativeQuery("select i.record_ref, i.name, i.status, i.appointment_expiry, i.email, i.mobile"
                            + " from dist_intermediary i join dist_policy_assignment a on a.intermediary_id = i.id"
                            + " where a.policy_ref = ?1 and a.ended_on is null")
                    .setParameter(1, policyRef).getResultList();
        }
        if (rows.isEmpty() && named == null) {
            basis = "Intermediary who sold the application for policy " + policyRef;
            rows = em.createNativeQuery("select i.record_ref, i.name, i.status, i.appointment_expiry, i.email, i.mobile"
                            + " from dist_intermediary i join ins_application ap on ap.intermediary_code = i.record_ref"
                            + " join ins_policy p on p.application_ref = ap.record_ref where p.record_ref = ?1")
                    .setParameter(1, policyRef).getResultList();
        }
        if (rows.isEmpty()) {
            return nobody;
        }
        Object[] row = (Object[]) rows.get(0);
        String ref = (String) row[0];
        String name = (String) row[1];
        String status = (String) row[2];
        java.time.LocalDate expiry = row[3] instanceof java.sql.Date d ? d.toLocalDate()
                : row[3] instanceof java.time.LocalDate l ? l : null;
        String unavailable = !"ACTIVE".equals(status) ? "Intermediary " + ref + " is " + status
                + ", so it is not authorised to receive policy messages."
                : expiry != null && expiry.isBefore(com.nsure.common.BusinessTime.today())
                        ? "Intermediary " + ref + "'s appointment expired on " + expiry + "." : null;
        return new Recipient(ref, name, null, (String) row[4], (String) row[5], basis + ": " + ref, unavailable, name);
    }

    /** The lender the event names (NS-SH09B-001): only an active lender with a contact address is messaged. */
    private Recipient lenderFor(DomainEvent event) {
        String lenderRef = event.text("lenderRef");
        if (lenderRef == null) {
            return new Recipient(null, null, null, null, null, null, null, null);
        }
        List<?> rows = em.createNativeQuery("select l.name, l.contact_email, l.active from crd_lender l"
                + " where l.record_ref = ?1").setParameter(1, lenderRef).getResultList();
        if (rows.isEmpty()) {
            return new Recipient(null, null, null, null, null, null, null, null);
        }
        Object[] row = (Object[]) rows.get(0);
        String name = (String) row[0];
        boolean active = row[2] instanceof Boolean b ? b : row[2] != null && !"0".equals(String.valueOf(row[2]))
                && !"false".equalsIgnoreCase(String.valueOf(row[2]));
        return new Recipient(lenderRef, name, null, (String) row[1], null, "Lender named on " + event.eventType() + " "
                + event.aggregateRef() + ": " + lenderRef, active ? null : "Lender " + lenderRef + " is not active.",
                null, true);
    }

    // ── provider status callbacks (Blueprint §5) ─────────────────────────────────────────────────────

    /**
     * Applies a provider status callback (already authenticated by its signature) to the message it names, keeping the
     * raw callback as delivery evidence. Unknown message ids and states that would move a message backwards are
     * ignored, so retried or out-of-order callbacks are harmless. Returns the status after the callback, or null.
     */
    @Transactional
    public String providerStatus(String providerMessageId, String status, String detail, String rawPayload) {
        String reported = upper(status);
        if (!Set.of(CommunicationMessage.DELIVERED, CommunicationMessage.READ, CommunicationMessage.FAILED)
                .contains(reported)) {
            throw new IllegalArgumentException("Status must be DELIVERED, READ or FAILED.");
        }
        CommunicationMessage message = em.createQuery(
                        "select m from CommunicationMessage m where m.providerMessageId = :id", CommunicationMessage.class)
                .setParameter("id", providerMessageId)
                .getResultStream().findFirst().orElse(null);
        if (message == null) {
            log.info("Status callback for unknown provider message {} ignored", providerMessageId);
            return null;
        }
        if (message.providerStatus(reported, detail)) {
            trail.changed(message, "Provider reported " + reported.toLowerCase(Locale.ROOT)
                    + (detail == null ? "" : ": " + detail), MessageEvent.PROVIDER, rawPayload, "provider");
            if (CommunicationMessage.FAILED.equals(message.getStatus())) {
                rules.fallback(message);
            }
        }
        return message.getStatus();
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────

    /** When the customer last wrote to us on the channel, for the WhatsApp customer-service window. */
    java.time.LocalDateTime lastInbound(String customerRef, String channel) {
        return em.createQuery("select max(i.receivedAt) from InboundCorrespondence i where i.customerRef = :ref "
                        + "and i.channel = :channel", java.time.LocalDateTime.class)
                .setParameter("ref", customerRef)
                .setParameter("channel", channel)
                .getSingleResult();
    }

    /** Customers whose verified Email or WhatsApp contact is {@code sender}: one match routes a reply, more is ambiguous. */
    List<CustomerAccount> customersWithContact(String channel, String sender) {
        String wanted = EMAIL.equals(channel) ? sender.trim().toLowerCase(Locale.ROOT) : digits(sender);
        if (wanted.isEmpty()) {
            return List.of();
        }
        java.util.Map<String, CustomerAccount> found = new java.util.LinkedHashMap<>();
        for (ChannelPreference p : em.createQuery("select p from ChannelPreference p where p.channel = :channel",
                ChannelPreference.class).setParameter("channel", channel).getResultList()) {
            String contact = p.getContact() == null ? "" : p.getContact();
            boolean match = EMAIL.equals(channel) ? contact.trim().equalsIgnoreCase(wanted) : digits(contact).equals(wanted);
            // Only a verified contact links a message to a customer (NS-SH09B-006, AT-SH09B-03).
            if (match && "Y".equals(p.getVerified())) {
                em.createQuery("select c from CustomerAccount c where c.ref = :ref", CustomerAccount.class)
                        .setParameter("ref", p.getCustomerRef()).getResultStream().findFirst()
                        .ifPresent(c -> found.put(c.getRef(), c));
            }
        }
        // The registered email and phone were verified when the customer was onboarded.
        if (EMAIL.equals(channel)) {
            em.createQuery("select c from CustomerAccount c where lower(c.email) = :email", CustomerAccount.class)
                    .setParameter("email", wanted).getResultList().forEach(c -> found.put(c.getRef(), c));
        } else {
            for (CustomerAccount c : em.createQuery("select c from CustomerAccount c where c.phone is not null",
                    CustomerAccount.class).getResultList()) {
                if (digits(c.getPhone()).equals(wanted)) {
                    found.put(c.getRef(), c);
                }
            }
        }
        return new ArrayList<>(found.values());
    }

    // ── delivery dashboard and conversations (SH09B workspace) ───────────────────────────────────────

    /** Per channel, the messages raised in the last {@code days} days by state, and per day raised/delivered/failed. */
    @Transactional(readOnly = true)
    public CommunicationViews.MetricsView metrics(Integer days) {
        user("READ_COMMUNICATION");
        int period = days == null ? 30 : days;
        if (period < 1 || period > 366) {
            throw new IllegalArgumentException("Choose a period of 1 to 366 days.");
        }
        java.time.LocalDate first = com.nsure.common.BusinessTime.today().minusDays(period - 1L);
        List<CommunicationMessage> raised = em.createQuery("select m from CommunicationMessage m where m.createdAt >= :from",
                        CommunicationMessage.class)
                .setParameter("from", first.atStartOfDay()).getResultList();
        List<CommunicationViews.ChannelMetrics> channels = new ArrayList<>();
        for (String channel : List.of(EMAIL, WHATSAPP)) {
            List<CommunicationMessage> mine = raised.stream().filter(m -> channel.equals(m.getChannel())).toList();
            long delivered = count(mine, CommunicationMessage.DELIVERED);
            long read = count(mine, CommunicationMessage.READ);
            long failed = count(mine, CommunicationMessage.FAILED);
            long inFlight = count(mine, CommunicationMessage.SUBMITTED) + count(mine, CommunicationMessage.ACCEPTED);
            long handed = delivered + read + failed + inFlight;
            channels.add(new CommunicationViews.ChannelMetrics(channel, mine.size(),
                    count(mine, CommunicationMessage.QUEUED), inFlight, delivered + read, read, failed,
                    count(mine, CommunicationMessage.SUPPRESSED),
                    handed == 0 ? null : Math.round((delivered + read) * 1000.0 / handed) / 10.0));
        }
        List<CommunicationViews.DayMetrics> byDay = new ArrayList<>();
        for (java.time.LocalDate day = first; !day.isAfter(com.nsure.common.BusinessTime.today()); day = day.plusDays(1)) {
            java.time.LocalDate d = day;
            List<CommunicationMessage> that = raised.stream()
                    .filter(m -> m.getCreatedAt().toLocalDate().equals(d)).toList();
            byDay.add(new CommunicationViews.DayMetrics(d.toString(), that.size(),
                    count(that, CommunicationMessage.DELIVERED) + count(that, CommunicationMessage.READ),
                    count(that, CommunicationMessage.FAILED)));
        }
        long unowned = em.createQuery("select count(m) from CommunicationMessage m where m.status = :failed"
                + " and m.owner is null", Long.class).setParameter("failed", CommunicationMessage.FAILED).getSingleResult();
        return new CommunicationViews.MetricsView(period, first.toString(), channels, byDay, unowned);
    }

    private static long count(List<CommunicationMessage> messages, String status) {
        return messages.stream().filter(m -> status.equals(m.getStatus())).count();
    }

    /**
     * A customer's conversation, oldest first: every message sent to them and every reply linked to them, with the
     * service case each belongs to (SH09B case conversation timeline).
     */
    @Transactional(readOnly = true)
    public List<CommunicationViews.ConversationItem> conversation(String customerRef) {
        user("READ_COMMUNICATION");
        CustomerAccount customer = customerByRef(customerRef);
        List<CommunicationViews.ConversationItem> items = new ArrayList<>();
        for (CommunicationMessage m : em.createQuery("select m from CommunicationMessage m where m.customerRef = :ref"
                + " and (m.recipientRole is null or m.recipientRole = :customer) order by m.id", CommunicationMessage.class)
                .setParameter("ref", customer.getRef()).setParameter("customer", CUSTOMER).getResultList()) {
            String caseRef = m.getBusinessRef() != null && m.getBusinessRef().startsWith("SR-") ? m.getBusinessRef() : "";
            items.add(new CommunicationViews.ConversationItem("OUT", CommunicationViews.time(m.getCreatedAt()),
                    m.getChannel(), m.getRef(), CommunicationViews.blank(m.getSubject()),
                    CommunicationViews.withoutSecrets(m.getBody()), m.getStatus(),
                    caseRef, m.getCreatedBy()));
        }
        for (InboundCorrespondence i : em.createQuery("select i from InboundCorrespondence i where i.customerRef = :ref"
                + " order by i.id", InboundCorrespondence.class).setParameter("ref", customer.getRef()).getResultList()) {
            items.add(new CommunicationViews.ConversationItem("IN", CommunicationViews.time(i.getReceivedAt()),
                    i.getChannel(), "IN-" + i.getId(), "", i.getBody(), i.getStatus(),
                    CommunicationViews.blank(i.getCaseRef()), CommunicationViews.mask(i.getSender())));
        }
        items.sort(java.util.Comparator.comparing(CommunicationViews.ConversationItem::at));
        return items;
    }

    // ── bulk operational notices (Blueprint §5) ──────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<CommunicationViews.BulkNoticeView> bulkNotices() {
        user("READ_COMMUNICATION");
        return em.createQuery("select b from BulkNotice b order by b.id desc", BulkNotice.class).setMaxResults(100)
                .getResultStream().map(this::bulkView).toList();
    }

    /** {templateId, policyStatus (default Active), product (optional), reason}: counted now, sent once approved. */
    @Transactional
    public CommunicationViews.BulkNoticeView requestBulkNotice(JsonNode body) {
        AppUser user = user("MANAGE_COMMUNICATION");
        if (body == null || !body.hasNonNull("templateId")) {
            throw new IllegalArgumentException("Choose an approved notice template.");
        }
        MessageTemplate template = noticeTemplate(body.get("templateId").asLong());
        String status = text(body, "policyStatus");
        status = status == null ? "Active" : status;
        String product = text(body, "product");
        String reason = text(body, "reason");
        if (reason == null || reason.length() < 10 || reason.length() > 1000) {
            throw new IllegalArgumentException("Give the reason for this notice (10 to 1000 characters).");
        }
        List<CustomerAccount> audience = audience(status, product);
        if (audience.isEmpty()) {
            throw new IllegalArgumentException("No customers hold " + (product == null ? "" : product + " ")
                    + "policies that are " + status + ".");
        }
        BulkNotice notice = new BulkNotice(template.getId(), product, status, reason, audience.size(),
                user.getUsername());
        em.persist(notice);
        em.flush();
        notice.numbered();
        return bulkView(notice);
    }

    /** Releases a notice requested by someone else: one message per customer, through the usual consent checks. */
    @Transactional
    public CommunicationViews.BulkNoticeView approveBulkNotice(String ref) {
        AppUser user = user("APPROVE_TEMPLATE");
        BulkNotice notice = pendingNotice(ref);
        if (user.getUsername().equalsIgnoreCase(notice.getRequestedBy())) {
            throw new NoAuthorizationException("You requested notice " + ref + "; someone else must approve it.");
        }
        MessageTemplate template = noticeTemplate(notice.getTemplateId());
        int queued = 0;
        int suppressed = 0;
        for (CustomerAccount customer : audience(notice.getPolicyStatus(), notice.getProduct())) {
            String dedupKey = "bulk:" + notice.getRef() + ":" + customer.getRef() + ":" + template.getChannel();
            Long existing = em.createQuery("select count(m) from CommunicationMessage m where m.dedupKey = :key",
                    Long.class).setParameter("key", dedupKey).getSingleResult();
            if (existing > 0) {
                continue;
            }
            CommunicationMessage message = new CommunicationMessage(dedupKey, null, Events.OPERATIONAL_NOTICE,
                    notice.getRef(), customer.getRef(), customer.getName(), template.getChannel(), user.getUsername());
            java.util.function.Function<String, String> values = field -> switch (field) {
                case MergeFields.CUSTOMER_REF -> customer.getRef();
                case MergeFields.PORTAL_LINK -> portalLink;
                case "customerName" -> customer.getName();
                default -> "";
            };
            message.content(template.getCode(), template.getVersion(),
                    MergeFields.render(template.getSubject(), values), MergeFields.render(template.getBody(), values));
            message.recipient(CUSTOMER, "Holds " + (notice.getProduct() == null ? "a" : "a " + notice.getProduct())
                    + " policy that is " + notice.getPolicyStatus() + ": bulk notice " + notice.getRef() + " requested by "
                    + notice.getRequestedBy() + ", approved by " + user.getUsername(), MessagePurposes.OPERATIONAL_NOTICE);
            route(message, customer, template.getChannel(), MessagePurposes.OPERATIONAL_NOTICE);
            save(message);
            trail.requested(message, user.getUsername(), null);
            if (CommunicationMessage.SUPPRESSED.equals(message.getStatus())) {
                suppressed++;
            } else {
                queued++;
            }
        }
        notice.sent(queued, suppressed, user.getUsername());
        audit.record(user.getUsername(), "Bulk notice approved", "Bulk notice", notice.getRef(),
                "Requested by " + notice.getRequestedBy() + ": " + notice.getReason() + "; " + queued + " queued, "
                        + suppressed + " suppressed");
        return bulkView(notice);
    }

    @Transactional
    public CommunicationViews.BulkNoticeView rejectBulkNotice(String ref) {
        AppUser user = user("APPROVE_TEMPLATE");
        BulkNotice notice = pendingNotice(ref);
        notice.rejected(user.getUsername());
        audit.record(user.getUsername(), "Bulk notice rejected", "Bulk notice", notice.getRef(),
                "Requested by " + notice.getRequestedBy() + ": " + notice.getReason());
        return bulkView(notice);
    }

    private BulkNotice pendingNotice(String ref) {
        BulkNotice notice = em.createQuery("select b from BulkNotice b where b.ref = :ref", BulkNotice.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Notice " + ref + " not found"));
        if (!BulkNotice.PENDING.equals(notice.getStatus())) {
            throw new com.nsure.common.exception.ConflictException("Notice " + ref + " is already "
                    + notice.getStatus() + ".");
        }
        return notice;
    }

    private MessageTemplate noticeTemplate(Long id) {
        MessageTemplate template = em.find(MessageTemplate.class, id);
        if (template == null || !MessageTemplate.APPROVED.equals(template.getStatus())
                || !Events.OPERATIONAL_NOTICE.equals(template.getEventType())
                || !CUSTOMER.equals(template.getAudience())) {
            throw new IllegalArgumentException("Choose an approved customer template written for OperationalNotice.");
        }
        return template;
    }

    private List<CustomerAccount> audience(String policyStatus, String product) {
        jakarta.persistence.TypedQuery<String> query = em.createQuery("select distinct p.customerRef from InsurancePolicy p"
                        + " where p.status = :status and p.customerRef is not null"
                        + (product == null ? "" : " and p.product = :product"), String.class)
                .setParameter("status", policyStatus);
        if (product != null) {
            query.setParameter("product", product);
        }
        List<String> refs = query.getResultList();
        if (refs.isEmpty()) {
            return List.of();
        }
        return em.createQuery("select c from CustomerAccount c where c.ref in :refs order by c.ref", CustomerAccount.class)
                .setParameter("refs", refs).getResultList();
    }

    private CommunicationViews.BulkNoticeView bulkView(BulkNotice b) {
        MessageTemplate template = em.find(MessageTemplate.class, b.getTemplateId());
        return new CommunicationViews.BulkNoticeView(b.getRef(), b.getTemplateId(),
                template == null ? "" : template.getCode() + " v" + template.getVersion(), b.getProduct(),
                b.getPolicyStatus(), b.getReason(), b.getRecipients(), b.getStatus(), b.getRequestedBy(),
                CommunicationViews.time(b.getRequestedAt()), b.getDecidedBy(), CommunicationViews.time(b.getDecidedAt()),
                b.getQueued(), b.getSuppressed());
    }

    /** Queues the message at the customer's contact for the channel, or suppresses it with the reason. */
    private void route(CommunicationMessage message, CustomerAccount customer, String channel, String purpose) {
        DeliveryRules.Route route = rules.route(customer, channel, purpose);
        if (route.reason() == null) {
            message.queue(route.contact());
        } else {
            message.suppress(route.contact(), route.reason());
        }
    }

    private CommunicationViews.CustomerPreferencesView preferencesOf(CustomerAccount customer) {
        List<CommunicationViews.PreferenceView> channels = new ArrayList<>();
        for (String channel : List.of(EMAIL, WHATSAPP, SMS)) {
            ChannelPreference preference = preference(customer.getRef(), channel);
            DeliveryRules.Route route = rules.route(customer, channel);
            String status = preference != null ? preference.getStatus()
                    : WHATSAPP.equals(channel) ? "NOT_SET" : ChannelPreference.OPTED_IN;
            boolean verified = preference != null ? "Y".equals(preference.getVerified())
                    : EMAIL.equals(channel) ? blankToNull(customer.getEmail()) != null
                    : SMS.equals(channel) && blankToNull(customer.getPhone()) != null;
            channels.add(new CommunicationViews.PreferenceView(channel, status, preference != null,
                    CommunicationViews.mask(route.contact()), verified ? "Y" : "N", route.reason() == null,
                    route.reason() == null ? "" : route.reason(),
                    preference == null ? "" : preference.getUpdatedBy(),
                    preference == null ? "" : CommunicationViews.time(preference.getUpdatedAt())));
        }
        List<CommunicationViews.PurposePreferenceView> purposes = new ArrayList<>();
        List<DeliveryRules.PurposeChoice> choices = rules.choices(customer.getRef());
        for (DeliveryRules.PurposeRule rule : rules.purposes()) {
            List<DeliveryRules.PurposeChoice> mine = choices.stream().filter(c -> c.purpose().equals(rule.purpose()))
                    .toList();
            String summary = rule.marketing()
                    ? mine.stream().anyMatch(c -> ChannelPreference.OPTED_IN.equals(c.status())) ? "OPTED_IN" : "NOT_SET"
                    : mine.stream().anyMatch(c -> ChannelPreference.OPTED_OUT.equals(c.status())) ? "OPTED_OUT"
                    : "DEFAULT";
            purposes.add(new CommunicationViews.PurposePreferenceView(rule.purpose(), rule.label(), rule.contractual(),
                    rule.customerMayOptOut(), rule.marketing(), rule.fallbackChannels(), summary, mine));
        }
        return new CommunicationViews.CustomerPreferencesView(customer.getRef(), customer.getName(), channels, purposes);
    }

    private ChannelPreference preference(String customerRef, String channel) {
        return em.createQuery("select p from ChannelPreference p where p.customerRef = :ref and p.channel = :channel",
                        ChannelPreference.class)
                .setParameter("ref", customerRef)
                .setParameter("channel", channel)
                .getResultStream().findFirst().orElse(null);
    }

    /** Where an account message went: the message, its status, the masked contact and the reason it was held. */
    public record AccountMessage(String messageRef, String channel, String status, String sentTo, String reason) {
    }

    /**
     * NS-15: queues a portal invitation for the customer through the normal send queue (so delivery is retried and
     * traced like any other message): by Email, or by SMS when there is no usable email address. It is an account
     * message, so purpose opt-outs do not stop it; a channel opt-out does. Staff never see the link: every view of the
     * body hides its token ({@link CommunicationViews#withoutSecrets}), and {@link #redactAccountMessage} removes it
     * once the invite is used, replaced or expired.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public AccountMessage queueAccountInvite(CustomerAccount customer, String username, String link,
            java.time.LocalDateTime expiresAt, String actor) {
        String channel = EMAIL;
        DeliveryRules.Route route = rules.route(customer, EMAIL);
        if (route.reason() != null) {
            DeliveryRules.Route sms = rules.route(customer, SMS);
            if (sms.reason() == null) {
                channel = SMS;
                route = sms;
            }
        }
        String until = expiresAt.withSecond(0).withNano(0).toString().replace('T', ' ');
        String subject = "Set up your customer portal account";
        String content = "Hello " + customer.getName() + ", your customer portal account is ready. Your username is "
                + username + ". Choose your own password here: " + link + " . The link works once and expires on "
                + until + ". Nobody from our team will ask you for it. If you did not expect this message, ignore it.";
        CommunicationMessage message = new CommunicationMessage("invite:" + UUID.randomUUID(), null, "PortalInvite",
                customer.getRef(), customer.getRef(), customer.getName(), channel, actor);
        message.content(null, null, SMS.equals(channel) ? null : subject, content);
        message.recipient(CUSTOMER, "Customer " + customer.getRef() + ": portal sign-in invitation for " + username,
                MessagePurposes.SERVICE_UPDATE);
        if (route.reason() == null) {
            message.queue(route.contact());
        } else {
            message.suppress(route.contact(), route.reason());
        }
        save(message);
        trail.requested(message, actor, null);
        return new AccountMessage(message.getRef(), channel, message.getStatus(),
                CommunicationViews.mask(message.getContact()), route.reason());
    }

    /** NS-15: takes the one-time link out of an account message once it can no longer be used. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void redactAccountMessage(String messageRef, String why) {
        if (messageRef == null) {
            return;
        }
        em.createQuery("select m from CommunicationMessage m where m.ref = :ref", CommunicationMessage.class)
                .setParameter("ref", messageRef).getResultStream().findFirst()
                .ifPresent(m -> m.redactBody(CommunicationViews.withoutSecrets(m.getBody())
                        .replace("token=[hidden]", "token=[removed: " + why + "]")));
    }

    private CustomerAccount customerByRef(String ref) {
        if (ref == null || ref.isBlank()) {
            throw new IllegalArgumentException("Give the customer reference, e.g. CUS-1001.");
        }
        return em.createQuery("select c from CustomerAccount c where c.ref = :ref", CustomerAccount.class)
                .setParameter("ref", ref.trim().toUpperCase(Locale.ROOT))
                .getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Customer " + ref + " not found"));
    }

    private void save(CommunicationMessage message) {
        em.persist(message);
        em.flush();
        message.numbered();
    }

    private static void validateContent(String channel, String subject, String content) {
        if (content == null) {
            throw new IllegalArgumentException("Write the message body.");
        }
        if (content.length() > 2000) {
            throw new IllegalArgumentException("Keep the message body to 2000 characters.");
        }
        if (EMAIL.equals(channel) && subject == null) {
            throw new IllegalArgumentException("An email needs a subject.");
        }
        if (SMS.equals(channel) && content.length() > 480) {
            throw new IllegalArgumentException("Keep an SMS to 480 characters (three parts).");
        }
        if (subject != null && subject.length() > 200) {
            throw new IllegalArgumentException("Keep the subject to 200 characters.");
        }
    }

    private static String same(String what, String given, String existing, String code) {
        if (given != null && !given.equals(existing)) {
            throw new IllegalArgumentException("Every version of " + code + " has the " + what + " " + existing
                    + ". Use a new code for a different " + what + ".");
        }
        return existing;
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private static String braces(List<String> fields) {
        return String.join(", ", fields.stream().map(f -> "{{" + f + "}}").toList());
    }

    private static String label(String channel) {
        return DeliveryRules.label(channel);
    }

    static String digits(String value) {
        return value == null ? "" : value.replaceAll("[^0-9]", "");
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String upper(String value) {
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }

    static String text(JsonNode body, String field) {
        if (body == null) {
            return null;
        }
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asText().trim();
        return text.isEmpty() ? null : text;
    }
}
