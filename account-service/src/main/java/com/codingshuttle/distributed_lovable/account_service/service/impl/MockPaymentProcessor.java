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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.payment.provider", havingValue = "mock")
public class MockPaymentProcessor implements PaymentProcessor {

    private final AuthUtil authUtil;
    private final PlanRepository planRepository;
    private final UserRepository userRepository;
    private final SubscriptionService subscriptionService;

    @Value("${app.frontend.url:http://localhost:5173}")
    private String frontendUrl;

    @Override
    public CheckoutResponse createCheckoutSessionUrl(CheckoutRequest request) {
        Plan plan = planRepository.findById(request.planId()).orElseThrow(() ->
                new ResourceNotFoundException("Plan", request.planId().toString()));

        Long userId = authUtil.getCurrentUserId();
        User user = userRepository.findById(userId).orElseThrow(() ->
                new ResourceNotFoundException("User", userId.toString()));

        String mockSubscriptionId = "sub_mock_" + UUID.randomUUID().toString().substring(0, 8);
        String mockCustomerId = "cust_mock_" + userId;

        // Auto-activate plan in mock mode
        subscriptionService.activateSubscription(userId, plan.getId(), mockSubscriptionId, mockCustomerId);
        subscriptionService.updateSubscription(
                mockSubscriptionId,
                SubscriptionStatus.ACTIVE,
                Instant.now(),
                Instant.now().plusSeconds(30 * 86400),
                false,
                plan.getId()
        );

        log.info("Mock payment processor: user {} upgraded to plan {}", userId, plan.getName());

        return new CheckoutResponse(frontendUrl + "/projects?upgraded=true");
    }

    @Override
    public PortalResponse openCustomerPortal() {
        return new PortalResponse(frontendUrl + "/projects");
    }
}
