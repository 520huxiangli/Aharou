-- 定时任务运行记录：每次触发落一条，供任务详情页展示历史与结果。
-- 表结构必须与 ScheduledTaskRunEntity 严格一致（列名、类型、可空性、索引名），否则 Room 启动校验会失败。
CREATE TABLE IF NOT EXISTS `scheduled_task_runs` (
    `id` TEXT NOT NULL,
    `taskId` TEXT NOT NULL,
    `sessionId` TEXT,
    `firedAt` INTEGER NOT NULL,
    `ok` INTEGER NOT NULL,
    `summary` TEXT NOT NULL DEFAULT '',
    `triggerType` TEXT NOT NULL DEFAULT 'time',
    PRIMARY KEY(`id`)
);

CREATE INDEX IF NOT EXISTS `index_scheduled_task_runs_taskId_firedAt`
    ON `scheduled_task_runs` (`taskId`, `firedAt`);
