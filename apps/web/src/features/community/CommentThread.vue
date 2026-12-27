<script setup>
import {ref} from 'vue';
import Icon from '../../Icon.vue';
import {formatDateTime} from '../../lib/format.js';

const props = defineProps({
  comments: { type: Array, default: () => [] },
  totalActive: { type: Number, default: 0 },
  busy: { type: Boolean, default: false },
  canPost: { type: Boolean, default: true },
});

const emit = defineEmits(['submit', 'delete', 'auth-required']);

const rootBody = ref('');
const replyTarget = ref(null); // { parentId, replyToUserId, replyToName }
const replyBody = ref('');

function submitRoot() {
  const text = rootBody.value.trim();
  if (!text) return;
  emit('submit', { body: text, parentId: null, replyToUserId: null });
  rootBody.value = '';
}

function openReply(comment, parentRootId) {
  if (!props.canPost) {
    emit('auth-required', '请先登录工作区后再回复评论；也可以开启「免登录体验」试玩示例讨论区。');
    return;
  }
  replyTarget.value = {
    parentId: parentRootId || comment.comment_id,
    replyToUserId: comment.author_id || null,
    replyToName: comment.author_name || '学习者',
  };
  replyBody.value = '';
}

function submitReply() {
  const text = replyBody.value.trim();
  if (!text || !replyTarget.value) return;
  emit('submit', {
    body: text,
    parentId: replyTarget.value.parentId,
    replyToUserId: replyTarget.value.replyToUserId,
    replyToUsername: replyTarget.value.replyToName,
  });
  replyBody.value = '';
  replyTarget.value = null;
}
</script>

<template>
  <section class="pf-comments" aria-label="楼中楼评论区" data-comment-thread>
    <header class="pf-comments__head">
      <h3><Icon name="message" :size="16" />学习讨论 · 楼中楼评论（<span class="pf-tabular" data-comment-total>{{ totalActive }}</span>）</h3>
      <small class="muted">评论仅作学习交流与观点反馈，不进入视频事实证据层。</small>
    </header>

    <form v-if="canPost" class="pf-comment-composer" @submit.prevent="submitRoot">
      <textarea
        v-model="rootBody"
        rows="2"
        maxlength="1000"
        placeholder="发表你的技术提问、笔记补充或观点反馈…"
        aria-label="发表评论"
        data-comment-input
      ></textarea>
      <div class="pf-inline-actions">
        <button type="submit" class="btn btn-primary btn-sm" :disabled="busy || !rootBody.trim()" data-comment-submit>
          发表评论
        </button>
      </div>
    </form>
    <p v-else class="muted pf-comment-login-hint" data-comment-login-hint>
      登录后可发表评论、回复讨论，并与课程同步进入双栏精读。
    </p>

    <div v-if="!comments.length" class="pf-empty-inline">
      <p class="muted">还没有评论，成为第一位发起技术讨论的学习者。</p>
    </div>

    <ul v-else class="pf-comment-list">
      <li v-for="node in comments" :key="node.comment_id" class="pf-comment-node" :data-comment-id="node.comment_id">
        <div class="pf-comment-card">
          <div class="pf-comment-card__meta">
            <strong>{{ node.author_name || `用户 #${node.author_id}` }}</strong>
            <span class="muted pf-tabular">{{ node.created_at ? formatDateTime(node.created_at) : '' }}</span>
            <button type="button" class="pf-link-btn" @click="openReply(node, node.comment_id)">回复</button>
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
          <p class="pf-comment-card__body">{{ node.body }}</p>
        </div>

        <ul v-if="node.replies?.length" class="pf-reply-list">
          <li v-for="reply in node.replies" :key="reply.comment_id" class="pf-reply-card" :data-comment-id="reply.comment_id">
            <div class="pf-comment-card__meta">
              <strong>{{ reply.author_name || `用户 #${reply.author_id}` }}</strong>
              <span v-if="reply.reply_to_username" class="pf-reply-at">回复 @{{ reply.reply_to_username }}</span>
              <span class="muted pf-tabular">{{ reply.created_at ? formatDateTime(reply.created_at) : '' }}</span>
              <button type="button" class="pf-link-btn" @click="openReply(reply, node.comment_id)">回复</button>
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
            <p class="pf-comment-card__body">{{ reply.body }}</p>
          </li>
        </ul>

        <form
          v-if="replyTarget && replyTarget.parentId === node.comment_id"
          class="pf-reply-composer"
          @submit.prevent="submitReply"
        >
          <input
            v-model="replyBody"
            :placeholder="`回复 @${replyTarget.replyToName}…`"
            aria-label="回复评论内容"
            data-reply-input
          />
          <button type="submit" class="btn btn-primary btn-sm" :disabled="busy || !replyBody.trim()">发送回复</button>
          <button type="button" class="btn btn-ghost btn-sm" @click="replyTarget = null">取消</button>
        </form>
      </li>
    </ul>
  </section>
</template>
