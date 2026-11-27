-- 多 Key「用完即删」开关：切到下一个 Key 后把上一个从列表里删掉。
ALTER TABLE `ai_providers` ADD COLUMN `deleteKeyAfterSwitch` INTEGER NOT NULL DEFAULT 0;
