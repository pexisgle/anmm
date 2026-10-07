CREATE TABLE `accounts` (
	`owner_id` text PRIMARY KEY,
	`key_id` text NOT NULL,
	`signing_public` text NOT NULL,
	`mcp_epoch` integer DEFAULT 0 NOT NULL
);
--> statement-breakpoint
CREATE TABLE `browser_sessions` (
	`id` text PRIMARY KEY,
	`owner_id` text NOT NULL,
	`expires` integer NOT NULL
);
--> statement-breakpoint
CREATE TABLE `changes` (
	`seq` integer PRIMARY KEY AUTOINCREMENT,
	`owner_id` text NOT NULL,
	`kind` text NOT NULL,
	`id` text NOT NULL,
	`version` integer NOT NULL,
	`mutation_id` text NOT NULL,
	`ciphertext` text NOT NULL,
	`fingerprint` text NOT NULL
);
--> statement-breakpoint
CREATE TABLE `commands` (
	`seq` integer PRIMARY KEY AUTOINCREMENT,
	`id` text NOT NULL,
	`owner_id` text NOT NULL,
	`device_id` text NOT NULL,
	`ciphertext` text NOT NULL,
	`state` text DEFAULT 'pending' NOT NULL,
	`lease_until` integer DEFAULT 0 NOT NULL,
	`claim_hash` text,
	CONSTRAINT `fk_commands_owner_id_accounts_owner_id_fk` FOREIGN KEY (`owner_id`) REFERENCES `accounts`(`owner_id`),
	CONSTRAINT `fk_commands_owner_id_device_id_devices_owner_id_id_fk` FOREIGN KEY (`owner_id`,`device_id`) REFERENCES `devices`(`owner_id`,`id`),
	CONSTRAINT "command_state" CHECK("state" IN ('pending','claimed','done'))
);
--> statement-breakpoint
CREATE TABLE `connections` (
	`id` text PRIMARY KEY,
	`owner_id` text NOT NULL,
	`expires` integer NOT NULL,
	`browser_hash` text NOT NULL,
	`challenge` text NOT NULL,
	`state` text DEFAULT 'pending' NOT NULL,
	`oauth_request` text NOT NULL,
	CONSTRAINT `fk_connections_owner_id_accounts_owner_id_fk` FOREIGN KEY (`owner_id`) REFERENCES `accounts`(`owner_id`)
);
--> statement-breakpoint
CREATE TABLE `devices` (
	`id` text PRIMARY KEY,
	`owner_id` text NOT NULL,
	`token_hash` text NOT NULL UNIQUE,
	`state` text DEFAULT 'pending' NOT NULL,
	`revoked` integer DEFAULT 0 NOT NULL,
	`activation_order` integer,
	CONSTRAINT "device_state" CHECK("state" IN ('pending','active')),
	CONSTRAINT "device_revoked" CHECK("revoked" IN (0,1)),
	CONSTRAINT "device_activation_positive" CHECK("activation_order" > 0),
	CONSTRAINT "device_active_order" CHECK("state" != 'active' OR "activation_order" IS NOT NULL)
);
--> statement-breakpoint
CREATE TABLE `enrollments` (
	`id` text PRIMARY KEY,
	`owner_id` text NOT NULL,
	`device_id` text NOT NULL UNIQUE,
	`challenge` text NOT NULL,
	`expires` integer NOT NULL,
	`state` text DEFAULT 'pending' NOT NULL,
	`ciphertext` text,
	`completion_marker` text,
	CONSTRAINT `fk_enrollments_device_id_devices_id_fk` FOREIGN KEY (`device_id`) REFERENCES `devices`(`id`),
	CONSTRAINT "enrollment_state" CHECK("state" IN ('pending','approved','completed','cancelled','expired'))
);
--> statement-breakpoint
CREATE TABLE `event_leases` (
	`id` text NOT NULL,
	`owner_id` text NOT NULL,
	`epoch` integer NOT NULL,
	`uri` text NOT NULL,
	`expires_at` integer NOT NULL,
	CONSTRAINT `event_leases_pk` PRIMARY KEY(`id`, `uri`),
	CONSTRAINT `fk_event_leases_owner_id_accounts_owner_id_fk` FOREIGN KEY (`owner_id`) REFERENCES `accounts`(`owner_id`)
);
--> statement-breakpoint
CREATE TABLE `auth_flows` (
	`id` text PRIMARY KEY,
	`purpose` text NOT NULL,
	`owner_id` text,
	`expires` integer NOT NULL,
	`consumed` text,
	`data` text NOT NULL
);
--> statement-breakpoint
CREATE TABLE `mcp_operations` (
	`owner_id` text NOT NULL,
	`operation_id` text NOT NULL,
	`fingerprint` text NOT NULL,
	`tool` text NOT NULL,
	`kind` text NOT NULL,
	`record_id` text NOT NULL,
	`record_version` integer NOT NULL,
	`finished_at` integer NOT NULL,
	`result` text,
	CONSTRAINT `mcp_operations_pk` PRIMARY KEY(`owner_id`, `operation_id`),
	CONSTRAINT `fk_mcp_operations_owner_id_accounts_owner_id_fk` FOREIGN KEY (`owner_id`) REFERENCES `accounts`(`owner_id`)
);
--> statement-breakpoint
CREATE TABLE `push_targets` (
	`device_id` text PRIMARY KEY,
	`owner_id` text NOT NULL,
	`fid` text NOT NULL UNIQUE,
	`updated_at` integer NOT NULL,
	CONSTRAINT `fk_push_targets_device_id_devices_id_fk` FOREIGN KEY (`device_id`) REFERENCES `devices`(`id`),
	CONSTRAINT `fk_push_targets_owner_id_accounts_owner_id_fk` FOREIGN KEY (`owner_id`) REFERENCES `accounts`(`owner_id`)
);
--> statement-breakpoint
CREATE TABLE `records` (
	`owner_id` text NOT NULL,
	`kind` text NOT NULL,
	`id` text NOT NULL,
	`version` integer NOT NULL,
	`mutation_id` text NOT NULL,
	`ciphertext` text NOT NULL,
	`fingerprint` text NOT NULL,
	`write_marker` text NOT NULL,
	CONSTRAINT `records_pk` PRIMARY KEY(`owner_id`, `kind`, `id`),
	CONSTRAINT `fk_records_owner_id_accounts_owner_id_fk` FOREIGN KEY (`owner_id`) REFERENCES `accounts`(`owner_id`),
	CONSTRAINT "record_kind" CHECK("kind" IN ('notification','task','memo','alarm','location','question','report','device')),
	CONSTRAINT "record_version" CHECK("version">0)
);
--> statement-breakpoint
CREATE TABLE `retired_mutations` (
	`owner_id` text NOT NULL,
	`mutation_id` text NOT NULL,
	`kind` text NOT NULL,
	`id` text NOT NULL,
	`fingerprint` text NOT NULL,
	CONSTRAINT `retired_mutations_pk` PRIMARY KEY(`owner_id`, `mutation_id`),
	CONSTRAINT `fk_retired_mutations_owner_id_accounts_owner_id_fk` FOREIGN KEY (`owner_id`) REFERENCES `accounts`(`owner_id`)
);
--> statement-breakpoint
CREATE TABLE `retired_records` (
	`owner_id` text NOT NULL,
	`kind` text NOT NULL,
	`id` text NOT NULL,
	CONSTRAINT `retired_records_pk` PRIMARY KEY(`owner_id`, `kind`, `id`),
	CONSTRAINT `fk_retired_records_owner_id_accounts_owner_id_fk` FOREIGN KEY (`owner_id`) REFERENCES `accounts`(`owner_id`),
	CONSTRAINT "retired_kind" CHECK("kind" IN ('task','notification'))
);
--> statement-breakpoint
CREATE INDEX `browser_session_expiry` ON `browser_sessions` (`expires`);--> statement-breakpoint
CREATE UNIQUE INDEX `change_owner_mutation` ON `changes` (`owner_id`,`mutation_id`);--> statement-breakpoint
CREATE INDEX `change_owner_seq` ON `changes` (`owner_id`,`seq`);--> statement-breakpoint
CREATE INDEX `change_record` ON `changes` (`owner_id`,`kind`,`id`);--> statement-breakpoint
CREATE UNIQUE INDEX `command_owner_id` ON `commands` (`owner_id`,`id`);--> statement-breakpoint
CREATE INDEX `command_device_state` ON `commands` (`owner_id`,`device_id`,`state`);--> statement-breakpoint
CREATE INDEX `connection_expiry` ON `connections` (`expires`);--> statement-breakpoint
CREATE INDEX `device_owner` ON `devices` (`owner_id`,`state`,`revoked`);--> statement-breakpoint
CREATE UNIQUE INDEX `device_owner_id` ON `devices` (`owner_id`,`id`);--> statement-breakpoint
CREATE UNIQUE INDEX `device_activation_order` ON `devices` (`owner_id`,`activation_order`);--> statement-breakpoint
CREATE INDEX `enrollment_expiry` ON `enrollments` (`state`,`expires`);--> statement-breakpoint
CREATE INDEX `event_owner_uri_expiry` ON `event_leases` (`owner_id`,`uri`,`expires_at`);--> statement-breakpoint
CREATE INDEX `event_expiry` ON `event_leases` (`expires_at`);--> statement-breakpoint
CREATE INDEX `auth_flow_expiry` ON `auth_flows` (`expires`);--> statement-breakpoint
CREATE INDEX `mcp_operations_owner_time` ON `mcp_operations` (`owner_id`,`finished_at`);--> statement-breakpoint
CREATE INDEX `mcp_operations_record` ON `mcp_operations` (`owner_id`,`kind`,`record_id`);--> statement-breakpoint
CREATE INDEX `push_owner` ON `push_targets` (`owner_id`);