-- SQLite 不能直接改写既有列的物理 DEFAULT；重建 ai_providers，把 streamEnabled 列默认值
-- 从历史迁移 71 的 1 改为 0，并将存量供应商的该开关重置为关闭。
ALTER TABLE `ai_providers` RENAME TO `ai_providers_old`;

CREATE TABLE `ai_providers` (
    `id` TEXT NOT NULL,
    `name` TEXT NOT NULL,
    `type` TEXT NOT NULL,
    `apiKey` TEXT NOT NULL,
    `multiKeyEnabled` INTEGER NOT NULL,
    `apiKeys` TEXT NOT NULL,
    `keyRotationStrategy` TEXT NOT NULL,
    `keyFailoverThreshold` INTEGER NOT NULL,
    `keyCooldownMinutes` INTEGER NOT NULL,
    `keySwitchStatusCodes` TEXT NOT NULL,
    `maxConcurrentRequests` INTEGER NOT NULL DEFAULT 0,
    `baseUrl` TEXT NOT NULL,
    `defaultModel` TEXT NOT NULL,
    `models` TEXT NOT NULL,
    `selectedModel` TEXT NOT NULL,
    `isEnabled` INTEGER NOT NULL,
    `useFullUrl` INTEGER NOT NULL,
    `useResponseApi` INTEGER NOT NULL,
    `useResponseWebSocket` INTEGER NOT NULL DEFAULT 0,
    `anthropicCacheBreakpoints` INTEGER NOT NULL,
    `openaiChatCacheKey` INTEGER NOT NULL,
    `streamEnabled` INTEGER NOT NULL DEFAULT 0,
    `balanceScriptPath` TEXT NOT NULL,
    `balanceRefreshInterval` INTEGER NOT NULL,
    `userAgent` TEXT NOT NULL,
    `customHeaders` TEXT NOT NULL,
    `sortOrder` INTEGER NOT NULL,
    `proxyEnabled` INTEGER NOT NULL,
    `proxyType` TEXT NOT NULL,
    `proxyHost` TEXT NOT NULL,
    `proxyPort` INTEGER NOT NULL,
    `proxyUsername` TEXT NOT NULL,
    `proxyPassword` TEXT NOT NULL,
    `scriptParams` TEXT NOT NULL,
    PRIMARY KEY(`id`)
);

INSERT INTO `ai_providers` (
    `id`, `name`, `type`, `apiKey`, `multiKeyEnabled`, `apiKeys`, `keyRotationStrategy`,
    `keyFailoverThreshold`, `keyCooldownMinutes`, `keySwitchStatusCodes`, `maxConcurrentRequests`,
    `baseUrl`, `defaultModel`, `models`, `selectedModel`, `isEnabled`, `useFullUrl`,
    `useResponseApi`, `useResponseWebSocket`, `anthropicCacheBreakpoints`, `openaiChatCacheKey`,
    `streamEnabled`, `balanceScriptPath`, `balanceRefreshInterval`, `userAgent`, `customHeaders`,
    `sortOrder`, `proxyEnabled`, `proxyType`, `proxyHost`, `proxyPort`, `proxyUsername`,
    `proxyPassword`, `scriptParams`
)
SELECT
    `id`, `name`, `type`, `apiKey`, `multiKeyEnabled`, `apiKeys`, `keyRotationStrategy`,
    `keyFailoverThreshold`, `keyCooldownMinutes`, `keySwitchStatusCodes`, `maxConcurrentRequests`,
    `baseUrl`, `defaultModel`, `models`, `selectedModel`, `isEnabled`, `useFullUrl`,
    `useResponseApi`, `useResponseWebSocket`, `anthropicCacheBreakpoints`, `openaiChatCacheKey`,
    0, `balanceScriptPath`, `balanceRefreshInterval`, `userAgent`, `customHeaders`,
    `sortOrder`, `proxyEnabled`, `proxyType`, `proxyHost`, `proxyPort`, `proxyUsername`,
    `proxyPassword`, `scriptParams`
FROM `ai_providers_old`;

DROP TABLE `ai_providers_old`;
