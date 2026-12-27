-- S8-04: Preserve honest NULL semantics for unobserved provider token usage and cap contraction.
-- Unreported usage or unobserved output cap reduction must remain SQL NULL instead of fabricated 0 / false.

ALTER TABLE pf_attempt_metrics
    MODIFY COLUMN input_tokens INT NULL DEFAULT NULL,
    MODIFY COLUMN output_tokens INT NULL DEFAULT NULL,
    MODIFY COLUMN cached_tokens INT NULL DEFAULT NULL,
    MODIFY COLUMN prefix_hit_ratio DECIMAL(5,4) NULL DEFAULT NULL,
    MODIFY COLUMN cap_reduced BOOLEAN NULL DEFAULT NULL;
