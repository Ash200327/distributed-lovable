package com.codingshuttle.distributed_lovable.account_service.service.impl;

import com.codingshuttle.distributed_lovable.account_service.dto.subscription.CheckoutRequest;
import com.codingshuttle.distributed_lovable.account_service.dto.subscription.CheckoutResponse;
import com.codingshuttle.distributed_lovable.account_service.dto.subscription.PortalResponse;
import com.codingshuttle.distributed_lovable.account_service.entity.Plan;
import com.codingshuttle.distributed_lovable.account_service.entity.User;
import com.codingshuttle.distributed_lovable.account_service.repository.PlanRepository;
import com.codingshuttle.distributed_lovable.account_service.repository.UserRepository;
import com.codingshuttle.distributed_lovable.account_service.service.PaymentProcessor;
import com.codingshuttle.distributed_lovable.account_service.service.SubscriptionService;
import com.codingshuttle.distributed_lovable.common_lib.enums.SubscriptionStatus;
import com.codingshuttle.distributed_lovable.common_lib.error.ResourceNotFoundException;
import com.codingshuttle.distributed_lovable.common_lib.security.AuthUtil;
import com.razorpay.RazorpayClient;
import com.razorpay.Subscription;
import com.razorpay.Utils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Instant;

@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.payment.provider", havingValue = "razorpay", matchIfMissing = true)
public class RazorpayPaymentProcessor implements PaymentProcessor {

    private final AuthUtil authUtil;
    private final PlanRepository planRepository;
    private final UserRepository userRepository;
    private final SubscriptionService subscriptionService;
    private final RazorpayClient razorpayClient;

    @Value("${app.frontend.url:http://localhost:5173}")
    private String frontendUrl;

    @Value("${razorpay.webhook-secret:placeholder_secret}")
    private String webhookSecret;

    @Override
    public CheckoutResponse createCheckoutSessionUrl(CheckoutRequest request) {
        Plan plan = planRepository.findById(request.planId()).orElseThrow(() ->
                new ResourceNotFoundException("Plan", request.planId().toString()));

        Long userId = authUtil.getCurrentUserId();
        User user = userRepository.findById(userId).orElseThrow(() ->
                new ResourceNotFoundException("User", userId.toString()));

        try {
            JSONObject subRequest = new JSONObject();
            // Use razorpayPlanId if configured, fallback to stripePriceId or default demo plan id
            String planId = plan.getRazorpayPlanId() != null ? plan.getRazorpayPlanId() : plan.getStripePriceId();
            if (planId == null || planId.isBlank()) {
                planId = "plan_demo_" + plan.getId();
            }

            subRequest.put("plan_id", planId);
            subRequest.put("total_count", 12); // 12 billing cycles (1 year)
            subRequest.put("quantity", 1);
            subRequest.put("customer_notify", 1);

            JSONObject notes = new JSONObject();
            notes.put("user_id", userId.toString());
            notes.put("plan_id", plan.getId().toString());
            notes.put("username", user.getUsername());
            subRequest.put("notes", notes);

            log.info("Creating Razorpay subscription for user: {}, plan: {}", userId, planId);
            Subscription subscription = razorpayClient.subscriptions.create(subRequest);

            String shortUrl = subscription.get("short_url");
            String subscriptionId = subscription.get("id");

            // Register pending subscription
            subscriptionService.activateSubscription(userId, plan.getId(), subscriptionId, user.getRazorpayCustomerId());

            if (shortUrl != null && !shortUrl.isBlank()) {
                return new CheckoutResponse(shortUrl);
            }

            return new CheckoutResponse(frontendUrl + "/projects?subscription_id=" + subscriptionId);
        } catch (Exception e) {
            log.error("Failed to create Razorpay subscription: {}", e.getMessage(), e);
            throw new RuntimeException("Razorpay subscription creation failed: " + e.getMessage(), e);
        }
    }

    @Override
    public PortalResponse openCustomerPortal() {
        return new PortalResponse(frontendUrl + "/projects");
    }

    public void handleRazorpayWebhook(String payload, String signature) {
        try {
            boolean isValid = Utils.verifyWebhookSignature(payload, signature, webhookSecret);
            if (!isValid) {
                log.warn("Invalid Razorpay webhook signature");
                throw new SecurityException("Invalid webhook signature");
            }

            JSONObject event = new JSONObject(payload);
            String eventType = event.getString("event");
            log.info("Received Razorpay webhook event: {}", eventType);

            if (!event.has("payload") || !event.getJSONObject("payload").has("subscription")) {
                log.debug("Event {} does not contain subscription payload", eventType);
                return;
            }

            JSONObject subEntity = event.getJSONObject("payload")
                    .getJSONObject("subscription")
                    .getJSONObject("entity");

            String subscriptionId = subEntity.getString("id");
            JSONObject notes = subEntity.optJSONObject("notes");
            Long userId = notes != null && notes.has("user_id") ? Long.parseLong(notes.getString("user_id")) : null;
            Long planId = notes != null && notes.has("plan_id") ? Long.parseLong(notes.getString("plan_id")) : null;

            switch (eventType) {
                case "subscription.activated", "subscription.charged" -> {
                    if (userId != null && planId != null) {
                        subscriptionService.activateSubscription(userId, planId, subscriptionId, null);
                    }
                    Instant start = subEntity.has("current_start") && !subEntity.isNull("current_start")
                            ? Instant.ofEpochSecond(subEntity.getLong("current_start")) : Instant.now();
                    Instant end = subEntity.has("current_end") && !subEntity.isNull("current_end")
                            ? Instant.ofEpochSecond(subEntity.getLong("current_end")) : Instant.now().plusSeconds(30 * 86400);

                    subscriptionService.updateSubscription(subscriptionId, SubscriptionStatus.ACTIVE, start, end, false, planId);
                    log.info("Razorpay subscription {} activated for user {}", subscriptionId, userId);
                }
                case "subscription.cancelled" -> {
                    subscriptionService.cancelSubscription(subscriptionId);
                    log.info("Razorpay subscription {} cancelled", subscriptionId);
                }
                case "subscription.halted", "subscription.pending" -> {
                    subscriptionService.markSubscriptionPastDue(subscriptionId);
                    log.info("Razorpay subscription {} marked as past due", subscriptionId);
                }
                default -> log.debug("Unhandled Razorpay event: {}", eventType);
            }
        } catch (Exception e) {
            log.error("Error processing Razorpay webhook: {}", e.getMessage(), e);
            throw new RuntimeException("Webhook processing error: " + e.getMessage(), e);
        }
    }
}
