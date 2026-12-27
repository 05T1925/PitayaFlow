-- Batch 3: Public learning channels, video-channel tagging, viewer social interactions
-- (likes, favorites, follows), lock-free watch history, and nested two-level comments.

CREATE TABLE pf_channel (
    slug VARCHAR(48) NOT NULL PRIMARY KEY,
    name VARCHAR(64) NOT NULL,
    description VARCHAR(255) NOT NULL,
    sort_order INT NOT NULL DEFAULT 0
);

INSERT INTO pf_channel (slug, name, description, sort_order) VALUES
    ('interview-review', '面试复盘', '真实面试逐题复盘、追问拆解与回答优化沉淀', 10),
    ('backend-arch', '后端架构', '分布式系统、高并发、存储引擎与服务端工程实践', 20),
    ('ai-agent', 'AI 与 Agent', '大模型应用、Agent 工作流、上下文工程与评测实践', 30),
    ('algorithms', '算法与数据结构', '高频算法题解、复杂度分析与手写代码思路', 40),
    ('frontend-ui', '前端与工程', '现代前端框架、交互性能、工程化与可视化实践', 50),
    ('career-notes', '求职经验', '简历迭代、项目表达、投递节奏与面试心态复盘', 60);

CREATE TABLE pf_video_channel (
    video_id CHAR(36) NOT NULL PRIMARY KEY,
    channel_slug VARCHAR(48) NOT NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT fk_video_channel_slug FOREIGN KEY (channel_slug) REFERENCES pf_channel(slug),
    INDEX idx_pf_video_channel_slug (channel_slug, updated_at)
);

CREATE TABLE pf_video_reaction (
    owner_id BIGINT NOT NULL,
    video_id CHAR(36) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (owner_id, video_id, kind),
    INDEX idx_pf_video_reaction_video_kind (video_id, kind, created_at)
);

CREATE TABLE pf_user_follow (
    follower_id BIGINT NOT NULL,
    followee_id BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (follower_id, followee_id),
    INDEX idx_pf_user_follow_followee (followee_id, created_at)
);

-- Deliberately no foreign key to pf_public_video so frequent playback progress upserts
-- never take shared InnoDB locks on video rows.
CREATE TABLE pf_watch_history (
    owner_id BIGINT NOT NULL,
    video_id CHAR(36) NOT NULL,
    position_ms BIGINT NOT NULL DEFAULT 0,
    duration_ms BIGINT NOT NULL DEFAULT 0,
    completed BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (owner_id, video_id),
    INDEX idx_pf_watch_history_owner_recent (owner_id, updated_at, video_id)
);

-- Audience comments are strictly separated from video factual segments and private interview data.
CREATE TABLE pf_video_comment (
    id CHAR(36) NOT NULL PRIMARY KEY,
    video_id CHAR(36) NOT NULL,
    author_id BIGINT NOT NULL,
    parent_id CHAR(36) NULL,
    root_id CHAR(36) NOT NULL,
    reply_to_user_id BIGINT NULL,
    body VARCHAR(1000) NOT NULL,
    like_count INT NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    INDEX idx_pf_video_comment_tree (video_id, root_id, created_at),
    INDEX idx_pf_video_comment_video_status (video_id, status, created_at)
);
