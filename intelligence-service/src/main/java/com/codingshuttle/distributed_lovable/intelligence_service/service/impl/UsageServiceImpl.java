package com.codingshuttle.distributed_lovable.intelligence_service.service.impl;

import com.codingshuttle.distributed_lovable.common_lib.dto.PlanDto;
import com.codingshuttle.distributed_lovable.common_lib.enums.MessageRole;
import com.codingshuttle.distributed_lovable.common_lib.security.AuthUtil;
import com.codingshuttle.distributed_lovable.intelligence_service.client.AccountClient;
import com.codingshuttle.distributed_lovable.intelligence_service.entity.UsageLog;
import com.codingshuttle.distributed_lovable.intelligence_service.repository.ChatMessageRepository;
import com.codingshuttle.distributed_lovable.intelligence_service.repository.UsageLogRepository;
import com.codingshuttle.distributed_lovable.intelligence_service.service.UsageService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

@RequiredArgsConstructor
@Service
public class UsageServiceImpl implements UsageService {

    private final UsageLogRepository usageLogRepository;
    private final ChatMessageRepository chatMessageRepository;
    private final AuthUtil authUtil;
    private final AccountClient accountClient;

    @Value("${app.ai.free-max-messages:5}")
    private int freeMaxMessages;

    @Value("${app.ai.global-daily-messages:100}")
    private int globalDailyMessageLimit;

    @Override
    public void recordTokenUsage(Long userId, int actualTokens) {
        LocalDate today = LocalDate.now();

        UsageLog todayLog = usageLogRepository.findByUserIdAndDate(userId, today).
                orElseGet(() -> createNewDailyLog(userId, today));

        todayLog.setTokensUsed(todayLog.getTokensUsed() + actualTokens);
        usageLogRepository.save(todayLog);
    }

    @Override
    public void checkDailyTokensUsage() {
        Long userId = authUtil.getCurrentUserId();
        PlanDto plan = accountClient.getCurrentSubscribedPlanByUser();

        if (plan != null && Boolean.TRUE.equals(plan.unlimitedAi())) {
            return;
        }

        // Global platform-wide daily guard against multi-account signup spam
        Instant startOfDayUtc = LocalDate.now(ZoneOffset.UTC).atStartOfDay().toInstant(ZoneOffset.UTC);
        long globalMessagesToday = chatMessageRepository.countByRoleAndCreatedAtAfter(MessageRole.USER, startOfDayUtc);
        if (globalMessagesToday >= globalDailyMessageLimit) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Platform daily demo AI limit reached. Please try again tomorrow!");
        }

        // Per-user Free Tier message cap (5 AI messages)
        long userMessageCount = chatMessageRepository.countByChatSession_Id_UserIdAndRole(userId, MessageRole.USER);
        if (userMessageCount >= freeMaxMessages) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Free tier limit reached (" + freeMaxMessages + " AI messages). Upgrade plan to continue.");
        }

        LocalDate today = LocalDate.now();
        UsageLog todayLog = usageLogRepository.findByUserIdAndDate(userId, today).
                orElseGet(() -> createNewDailyLog(userId, today));

        int currentUsage = todayLog.getTokensUsed() != null ? todayLog.getTokensUsed() : 0;
        int limit = (plan != null && plan.maxTokensPerDay() != null) ? plan.maxTokensPerDay() : 25000;

        if (currentUsage >= limit) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Daily token limit reached, Upgrade now");
        }
    }

    private UsageLog createNewDailyLog(Long userId, LocalDate date) {
        UsageLog newLog = UsageLog.builder()
                .userId(userId)
                .date(date)
                .tokensUsed(0)
                .build();
        return usageLogRepository.save(newLog);
    }
}
