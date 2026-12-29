<script setup>
import {computed, nextTick, ref} from 'vue';
import Icon from '../../Icon.vue';
import CommentBody from './CommentBody.vue';
import {formatStamp, formatDateTime} from '../../lib/format.js';

const props = defineProps({
  nextCursor: { type: String, default: null },
  comments: { type: Array, default: () => [] },
  totalActive: { type: Number, default: 0 },
  busy: { type: Boolean, default: false },
  canPost: { type: Boolean, default: true },
  canPin: { type: Boolean, default: false },
  videoOwnerId: { type: [Number, String], default: null },
  currentMs: { type: Number, default: 0 },
  maxMs: { type: Number, default: undefined },
  sort: { type: String, default: 'hot' },
});

const emit = defineEmits(['submit', 'delete', 'edit', 'toggle-pin', 'auth-required', 'sort-change', 'toggle-like', 'seek', 'load-more', 'load-replies']);

const rootBody = ref('');
const replyTarget = ref(null); // { rootId, parentId, replyToUserId, replyToName }
const replyBody = ref('');
const replyInputRef = ref(null);
const editingId = ref('');
const editBody = ref('');
const expandedThreads = ref(new Set());
const timedOnly = ref(false);

const TIME_RE = /\b\d{1,2}:\d{2}(?::\d{2})?\b/;

const hasPreAuthored = computed(() =>
  (props.comments || []).some(node =>
    node?.origin === 'PRE_AUTHORED_DEMO'
    || (node?.replies || []).some(r => r?.origin === 'PRE_AUTHORED_DEMO'),
  ),
);

function hasTimeAnchor(node) {
  if (Number.isFinite(Number(node?.t_ref_ms)) && node?.t_ref_ms !== null) return true;
  if (TIME_RE.test(String(node?.body || ''))) return true;
  return (node?.replies || []).some(r => TIME_RE.test(String(r?.body || '')));
}

const displayedComments = computed(() => {
  const list = Array.isArray(props.comments) ? props.comments : [];
  if (!timedOnly.value) return list;
  return list.filter(hasTimeAnchor);
});

function avatarLetter(name, fallbackId) {
  const clean = String(name || '').trim();
  if (clean) return [...clean][0].toUpperCase();
  return fallbackId ? String(fallbackId)[0] : 'U';
}

function isUpAuthor(authorId) {
  return props.videoOwnerId !== null && props.videoOwnerId !== undefined
    && String(authorId) === String(props.videoOwnerId);
}

function visibleReplies(node) {
  const list = Array.isArray(node?.replies) ? node.replies : [];
  if (list.length <= 2 || expandedThreads.value.has(node.comment_id)) {
    return list;
  }
  return list.slice(0, 2);
}

function toggleExpandReplies(commentId) {
  const next = new Set(expandedThreads.value);
  if (next.has(commentId)) next.delete(commentId);
  else next.add(commentId);
  expandedThreads.value = next;
}

function submitRoot() {
  const text = rootBody.value.trim();
  if (!text) return;
  emit('submit', {
    body: text,
    parentId: null,
    replyToUserId: null,
    onSuccess: () => {
      if (rootBody.value.trim() === text) rootBody.value = '';
    },
  });
}

function onComposerKeydown(event, handler) {
  if ((event.ctrlKey || event.metaKey) && event.key === 'Enter') {
    event.preventDefault();
    handler();
  }
}

function openReply(comment, root) {
  if (!props.canPost) {
    emit('auth-required', '请先登录工作区后再回复评论；也可以开启「免登录体验」试玩示例讨论区。');
    return;
  }
  replyTarget.value = {
    rootId: root.comment_id,
    parentId: root.status === 'DELETED' ? comment.comment_id : root.comment_id,
    replyToUserId: comment.author_id || null,
    replyToName: comment.author_name || '学习者',
  };
  replyBody.value = '';
  void nextTick(() => {
    const el = Array.isArray(replyInputRef.value) ? replyInputRef.value[0] : replyInputRef.value;
    el?.focus?.();
  });
}

function submitReply() {
  const text = replyBody.value.trim();
  if (!text || !replyTarget.value) return;
  const target = replyTarget.value;
  emit('submit', {
    body: text,
    parentId: target.parentId,
    replyToUserId: target.replyToUserId,
    replyToUsername: target.replyToName,
    onSuccess: () => {
      if (replyBody.value.trim() === text && replyTarget.value === target) {
        replyBody.value = '';
        replyTarget.value = null;
      }
    },
  });
}

function startEdit(comment) {
  editingId.value = comment.comment_id;
  editBody.value = String(comment.body || '');
}

function cancelEdit() {
  editingId.value = '';
  editBody.value = '';
}

function submitEdit(commentId) {
  const text = editBody.value.trim();
  if (!text) return;
  emit('edit', { commentId, body: text });
  cancelEdit();
}
</script>

<template>
  <section class="pf-comments" aria-label="楼中楼评论区" data-comment-thread>
    <header class="pf-comments__head">
      <div class="pf-ui-comment-toolbar">
        <div class="pf-ui-comment-title-wrap">
          <h3><Icon name="message" :size="16" />讨论区（<span class="pf-tabular" data-comment-total>{{ totalActive }}</span>）</h3>
          <span v-if="hasPreAuthored" class="pf-badge pf-badge--neutral" data-prewritten-badge>预写演示互动</span>
        </div>
        <div class="pf-ui-comment-sort" role="group" aria-label="评论排序与筛选">
          <button
            type="button"
            :class="{ 'is-active': sort === 'hot' }"
            data-comment-sort="hot"
            @click="emit('sort-change', 'hot')"
          >
            最热
          </button>
          <span class="muted">|</span>
          <button
            type="button"
            :class="{ 'is-active': sort === 'latest' }"
            data-comment-sort="latest"
            @click="emit('sort-change', 'latest')"
          >
            最新
          </button>
          <span class="muted">|</span>
          <button
            type="button"
            :class="{ 'is-active': timedOnly }"
            data-comment-filter-timed
            @click="timedOnly = !timedOnly"
          >
            仅看时间码
          </button>
        </div>
      </div>
      <small class="muted">评论是观众观点，不写入原片事实。输入 <code>01:30</code> 或点击时间胶囊可直达对应片段，<code>Ctrl/⌘+Enter</code> 快捷发布。</small>
    </header>

    <form v-if="canPost" class="pf-comment-composer" @submit.prevent="submitRoot">
      <textarea
        v-model="rootBody"
        rows="2"
        maxlength="1000"
        placeholder="分享想法、追问细节，或点击下方「插入当前时间」标记片段…"
        aria-label="发表评论"
        data-comment-input
        @keydown="onComposerKeydown($event, submitRoot)"
      ></textarea>
      <div class="pf-inline-actions">
        <button type="submit" class="btn btn-primary btn-sm" :disabled="busy || !rootBody.trim()" data-comment-submit>
          发表评论
        </button>
        <button type="button" class="btn btn-ghost btn-sm" data-comment-insert-time @click="rootBody = (rootBody ? rootBody + ' ' : '') + formatStamp(currentMs) + ' '">
          <Icon name="clock" :size="13" />插入当前时间 ({{ formatStamp(currentMs) }})
        </button>
        <span class="pf-ui-char-counter pf-tabular">{{ rootBody.length }} / 1000</span>
      </div>
    </form>
    <p v-else class="muted pf-comment-login-hint" data-comment-login-hint>
      登录后可发表评论或回复讨论。
    </p>

    <div v-if="!displayedComments.length" class="pf-empty-inline">
      <p class="muted">{{ timedOnly ? '当前没有带时间码锚点的评论，可取消「仅看时间码」查看全部讨论。' : '还没有评论，来聊聊你的想法。' }}</p>
    </div>

    <ul v-else class="pf-comment-list">
      <li v-for="node in displayedComments" :key="node.comment_id" class="pf-comment-node" :data-comment-id="node.comment_id">
        <div class="pf-comment-card pf-ui-comment-row">
          <span class="pf-ui-comment-avatar" aria-hidden="true">{{ avatarLetter(node.author_name, node.author_id) }}</span>
          <div class="pf-ui-comment-main">
            <div class="pf-comment-card__meta">
              <span v-if="node.is_pinned" class="pf-ui-pin-badge">置顶</span>
              <strong>{{ node.status === 'DELETED' ? '已删除' : (node.author_name || '用户 #' + node.author_id) }}</strong>
              <span v-if="isUpAuthor(node.author_id)" class="pf-ui-up-tag">UP</span>
              <span v-if="node.author_id === 999" class="pf-badge pf-badge--brand">我</span>
              <button
                v-if="Number.isFinite(Number(node.t_ref_ms)) && node.t_ref_ms !== null"
                type="button"
                class="pf-time-pill pf-tabular pf-comment-time-anchor"
                :title="node.anchor ? `关联原话：${node.anchor}` : '点击跳播到该时刻'"
                data-comment-time-anchor
                @click="emit('seek', Number(node.t_ref_ms))"
              >
                <Icon name="play" :size="10" />{{ formatStamp(Number(node.t_ref_ms)) }}
              </button>
              <span class="muted pf-tabular">{{ node.created_at ? formatDateTime(node.created_at) : '' }}</span>
              <span v-if="node.edited_at" class="pf-badge pf-badge--neutral" data-comment-edited>已编辑</span>
              <button
                v-if="node.status !== 'DELETED'"
                type="button"
                class="pf-ui-comment-like-btn pf-tabular"
                :class="{ 'is-liked': node.viewer_liked }"
                :data-comment-like="node.comment_id"
                @click="emit('toggle-like', node)"
              >
                <Icon name="heart" :size="12" /><span>{{ node.like_count || 0 }}</span>
              </button>
              <button v-if="node.status !== 'DELETED'" type="button" class="pf-link-btn" @click="openReply(node, node)">回复</button>
              <button
                v-if="canPin && node.status !== 'DELETED'"
                type="button"
                class="pf-link-btn"
                :data-pin-comment="node.comment_id"
                @click="emit('toggle-pin', node)"
              >
                {{ node.is_pinned ? '取消置顶' : '置顶' }}
              </button>
              <button
                v-if="node.can_edit && editingId !== node.comment_id"
                type="button"
                class="pf-link-btn"
                :data-edit-comment="node.comment_id"
                @click="startEdit(node)"
              >
                编辑
              </button>
              <button
                v-if="node.can_delete"
                type="button"
                class="pf-link-btn pf-link-btn--danger"
                :data-delete-comment="node.comment_id"
                @click="emit('delete', node.comment_id)"
              >
                删除
              </button>
            </div>
            <p v-if="node.anchor && node.status !== 'DELETED'" class="pf-comment-anchor-quote">
              “{{ node.anchor }}”
            </p>
            <form v-if="editingId === node.comment_id" class="pf-comment-edit-form" @submit.prevent="submitEdit(node.comment_id)">
              <textarea v-model="editBody" rows="2" maxlength="1000" aria-label="编辑评论内容" data-comment-edit-input></textarea>
              <div class="pf-inline-actions">
                <button type="submit" class="btn btn-primary btn-sm" :disabled="busy || !editBody.trim()">保存修改</button>
                <button type="button" class="btn btn-ghost btn-sm" @click="cancelEdit">取消</button>
              </div>
            </form>
            <p v-else class="pf-comment-card__body">
              <CommentBody :text="node.body" :max-ms="maxMs" @seek="emit('seek', $event)" />
            </p>
          </div>
        </div>

        <ul v-if="node.replies?.length" class="pf-reply-list">
          <li v-for="reply in visibleReplies(node)" :key="reply.comment_id" class="pf-reply-card pf-ui-comment-row" :data-comment-id="reply.comment_id">
            <span class="pf-ui-comment-avatar is-sm" aria-hidden="true">{{ avatarLetter(reply.author_name, reply.author_id) }}</span>
            <div class="pf-ui-comment-main">
              <div class="pf-comment-card__meta">
                <strong>{{ reply.author_name || `用户 #${reply.author_id}` }}</strong>
                <span v-if="isUpAuthor(reply.author_id)" class="pf-ui-up-tag">UP</span>
                <span v-if="reply.author_id === 999" class="pf-badge pf-badge--brand">我</span>
                <span v-if="reply.reply_to_username" class="pf-reply-at">回复 @{{ reply.reply_to_username }}</span>
                <span class="muted pf-tabular">{{ reply.created_at ? formatDateTime(reply.created_at) : '' }}</span>
                <span v-if="reply.edited_at" class="pf-badge pf-badge--neutral">已编辑</span>
                <button
                  type="button"
                  class="pf-ui-comment-like-btn pf-tabular"
                  :class="{ 'is-liked': reply.viewer_liked }"
                  :data-comment-like="reply.comment_id"
                  @click="emit('toggle-like', reply)"
                >
                  <Icon name="heart" :size="11" /><span>{{ reply.like_count || 0 }}</span>
                </button>
                <button type="button" class="pf-link-btn" @click="openReply(reply, node)">回复</button>
                <button
                  v-if="reply.can_edit && editingId !== reply.comment_id"
                  type="button"
                  class="pf-link-btn"
                  :data-edit-comment="reply.comment_id"
                  @click="startEdit(reply)"
                >
                  编辑
                </button>
                <button
                  v-if="reply.can_delete"
                  type="button"
                  class="pf-link-btn pf-link-btn--danger"
                  :data-delete-comment="reply.comment_id"
                  @click="emit('delete', reply.comment_id)"
                >
                  删除
                </button>
              </div>
              <form v-if="editingId === reply.comment_id" class="pf-comment-edit-form" @submit.prevent="submitEdit(reply.comment_id)">
                <textarea v-model="editBody" rows="2" maxlength="1000" aria-label="编辑回复内容"></textarea>
                <div class="pf-inline-actions">
                  <button type="submit" class="btn btn-primary btn-sm" :disabled="busy || !editBody.trim()">保存修改</button>
                  <button type="button" class="btn btn-ghost btn-sm" @click="cancelEdit">取消</button>
                </div>
              </form>
              <p v-else class="pf-comment-card__body">
                <CommentBody :text="reply.body" :max-ms="maxMs" @seek="emit('seek', $event)" />
              </p>
            </div>
          </li>
          <li v-if="node.next_reply_cursor && (node.replies.length <= 2 || expandedThreads.has(node.comment_id))" class="pf-reply-expand-row">
            <button type="button" class="pf-link-btn" :disabled="busy" data-load-replies
                    @click="expandedThreads.add(node.comment_id); emit('load-replies', node)">
              加载更多回复（已显示 {{ node.replies.length }} / {{ node.reply_count }}）
            </button>
          </li>
          <li v-if="node.replies.length > 2" class="pf-reply-expand-row">
            <button type="button" class="pf-link-btn" @click="toggleExpandReplies(node.comment_id)">
              {{ expandedThreads.has(node.comment_id) ? '收起回复' : `展开全部 ${node.replies.length} 条回复` }}
            </button>
          </li>
        </ul>

        <form v-if="replyTarget && replyTarget.rootId === node.comment_id" class="pf-reply-composer" @submit.prevent="submitReply">
          <textarea
            ref="replyInputRef"
            v-model="replyBody"
            rows="2"
            maxlength="1000"
            :placeholder="`回复 @${replyTarget.replyToName}…`"
            aria-label="回复评论"
            data-reply-input
            @keydown="onComposerKeydown($event, submitReply)"
          ></textarea>
          <div class="pf-inline-actions">
            <button type="button" class="btn btn-ghost btn-sm" data-reply-insert-time @click="replyBody = (replyBody ? replyBody + ' ' : '') + formatStamp(currentMs) + ' '">
              插入当前时间
            </button>
            <button type="submit" class="btn btn-primary btn-sm" :disabled="busy || !replyBody.trim()" data-reply-submit>
              发送回复
            </button>
            <button type="button" class="btn btn-ghost btn-sm" @click="replyTarget = null">取消</button>
          </div>
        </form>
      </li>
    </ul>
    <button v-if="nextCursor" type="button" class="btn btn-ghost btn-sm" data-load-comments
            :disabled="busy" @click="emit('load-more')">加载更多评论</button>
  </section>
</template>
