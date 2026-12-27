<script setup>
defineProps({
  name: { type: String, required: true },
  size: { type: [Number, String], default: 18 },
});
</script>

<template>
  <svg
    class="icon"
    :class="{ 'icon--spin': name === 'loader' }"
    :width="size"
    :height="size"
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    stroke-width="1.8"
    stroke-linecap="round"
    stroke-linejoin="round"
    aria-hidden="true"
    focusable="false"
  >
    <g v-if="name === 'logo'">
      <path d="M12 2.4c0 0-6.6 4.3-6.6 11.3A6.6 6.6 0 0 0 18.6 13.7C18.6 6.7 12 2.4 12 2.4Z" />
      <path d="M9.1 6.6 10.6 10 M14.9 6.6 13.4 10 M7.3 11.1l1.4 2.5 M16.7 11.1l-1.4 2.5" />
      <circle cx="12" cy="16.4" r="1" fill="currentColor" stroke="none" />
    </g>
    <g v-else-if="name === 'upload'"><path d="M12 16V4 M7 9l5-5 5 5 M4 16v3a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-3" /></g>
    <g v-else-if="name === 'mic'"><rect x="9" y="2" width="6" height="12" rx="3" /><path d="M5 11a7 7 0 0 0 14 0 M12 18v4 M8 22h8" /></g>
    <g v-else-if="name === 'video'"><rect x="2" y="5" width="14" height="14" rx="2" /><path d="m16 10 6-3v10l-6-3z" /></g>
    <g v-else-if="name === 'play'"><path d="M8 5l11 7-11 7z" fill="currentColor" stroke="none" /></g>
    <g v-else-if="name === 'download'"><path d="M12 4v12 M7 11l5 5 5-5 M4 20h16" /></g>
    <g v-else-if="name === 'trash'"><path d="M4 7h16 M9 7V4h6v3 M6 7l1 13h10l1-13 M10 11v6 M14 11v6" /></g>
    <g v-else-if="name === 'logout'"><path d="M10 4H5a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h5 M14 16l4-4-4-4 M18 12H9" /></g>
    <g v-else-if="name === 'check'"><path d="M20 6 9 17l-5-5" /></g>
    <g v-else-if="name === 'alert'"><path d="M12 3 2 20h20L12 3Z M12 9v5 M12 17h.01" /></g>
    <g v-else-if="name === 'info'"><circle cx="12" cy="12" r="9" /><path d="M12 11v6 M12 7h.01" /></g>
    <g v-else-if="name === 'clock'"><circle cx="12" cy="12" r="9" /><path d="M12 7v5l3 2" /></g>
    <g v-else-if="name === 'file'"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z M14 2v6h6 M8 13h8 M8 17h6" /></g>
    <g v-else-if="name === 'sparkle'"><path d="M12 3l1.8 5.2L19 10l-5.2 1.8L12 17l-1.8-5.2L5 10l5.2-1.8z M19 16l.6 2.4L22 19l-2.4.6L19 22l-.6-2.4L16 19l2.4-.6z" /></g>
    <g v-else-if="name === 'refresh'"><path d="M20 11a8 8 0 1 0-2.3 5.7 M20 5v6h-6" /></g>
    <g v-else-if="name === 'copy'"><rect x="9" y="9" width="12" height="12" rx="2" /><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1" /></g>
    <g v-else-if="name === 'camera'"><path d="M23 19a2 2 0 0 1-2 2H3a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h4l2-3h6l2 3h4a2 2 0 0 1 2 2z" /><circle cx="12" cy="13" r="4" /></g>
    <g v-else-if="name === 'edit'"><path d="M12 20h9 M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4z" /></g>
    <g v-else-if="name === 'chevron'"><path d="m9 18 6-6-6-6" /></g>
    <g v-else-if="name === 'grid'"><rect x="3" y="3" width="7" height="7" rx="1.5" /><rect x="14" y="3" width="7" height="7" rx="1.5" /><rect x="3" y="14" width="7" height="7" rx="1.5" /><rect x="14" y="14" width="7" height="7" rx="1.5" /></g>
    <g v-else-if="name === 'layers'"><path d="M12 2 2 7l10 5 10-5-10-5Z M2 12l10 5 10-5 M2 17l10 5 10-5" /></g>
    <g v-else-if="name === 'shield'"><path d="M12 2 20 5.5V12c0 5-3.5 8.5-8 10-4.5-1.5-8-5-8-10V5.5z" /><path d="m9 12 2 2 4-4" /></g>
    <g v-else-if="name === 'lock'"><rect x="4" y="10" width="16" height="12" rx="2" /><path d="M8 10V7a4 4 0 0 1 8 0v3" /></g>
    <g v-else-if="name === 'target'"><circle cx="12" cy="12" r="9" /><circle cx="12" cy="12" r="5" /><circle cx="12" cy="12" r="1" fill="currentColor" /></g>
    <g v-else-if="name === 'chart'"><path d="M4 20V10 M10 20V4 M16 20v-7 M22 20H2" /></g>
    <g v-else-if="name === 'book'"><path d="M4 4h7a3 3 0 0 1 3 3v13a3 3 0 0 0-3-3H4z M20 4h-3a3 3 0 0 0-3 3v13a3 3 0 0 1 3-3h3z" /></g>
    <g v-else-if="name === 'stop'"><rect x="6" y="6" width="12" height="12" rx="2" fill="currentColor" stroke="none" /></g>
    <g v-else-if="name === 'loader'"><path d="M12 3a9 9 0 1 0 9 9" /></g>
    <g v-else-if="name === 'users'"><path d="M17 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2 M9.5 11a4 4 0 1 0 0-8 4 4 0 0 0 0 8z M22 21v-2a4 4 0 0 0-3-3.9 M16 3.1a4 4 0 0 1 0 7.8" /></g>
    <g v-else-if="name === 'message'"><path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z" /></g>
    <g v-else-if="name === 'arrow'"><path d="M5 12h14 M13 6l6 6-6 6" /></g>
    <g v-else-if="name === 'wave'"><path d="M2 12h2 M6 8v8 M10 5v14 M14 8v8 M18 10v4 M22 12h-1" /></g>
    <g v-else-if="name === 'plus'"><path d="M12 5v14 M5 12h14" /></g>
    <g v-else-if="name === 'x'"><path d="M18 6 6 18 M6 6l12 12" /></g>
    <g v-else-if="name === 'search'"><circle cx="11" cy="11" r="7" /><path d="m20 20-3.5-3.5" /></g>
    <g v-else-if="name === 'menu'"><path d="M4 7h16 M4 12h16 M4 17h16" /></g>
    <g v-else-if="name === 'sort'"><path d="M7 4v16 M4 17l3 3 3-3 M14 7h7 M14 12h5 M14 17h3" /></g>
    <g v-else-if="name === 'sun'"><circle cx="12" cy="12" r="4" /><path d="M12 2v2 M12 20v2 M4.9 4.9l1.4 1.4 M17.7 17.7l1.4 1.4 M2 12h2 M20 12h2 M4.9 19.1l1.4-1.4 M17.7 6.3l1.4-1.4" /></g>
    <g v-else-if="name === 'moon'"><path d="M21 12.8A8.5 8.5 0 1 1 11.2 3a6.5 6.5 0 0 0 9.8 9.8Z" /></g>
    <g v-else-if="name === 'auto'"><circle cx="12" cy="12" r="9" /><path d="M12 3v18" /><path d="M12 3a9 9 0 0 1 0 18Z" fill="currentColor" stroke="none" /></g>
    <g v-else-if="name === 'settings'"><circle cx="12" cy="12" r="3" /><path d="M19.4 15a1.7 1.7 0 0 0 .3 1.9l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.7 1.7 0 0 0-1.9-.3 1.7 1.7 0 0 0-1 1.5V21a2 2 0 1 1-4 0v-.1a1.7 1.7 0 0 0-1-1.6 1.7 1.7 0 0 0-1.9.3l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.7 1.7 0 0 0 .3-1.9 1.7 1.7 0 0 0-1.5-1H3a2 2 0 1 1 0-4h.1a1.7 1.7 0 0 0 1.6-1 1.7 1.7 0 0 0-.3-1.9l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.7 1.7 0 0 0 1.9.3H9a1.7 1.7 0 0 0 1-1.5V3a2 2 0 1 1 4 0v.1a1.7 1.7 0 0 0 1 1.5 1.7 1.7 0 0 0 1.9-.3l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.7 1.7 0 0 0-.3 1.9V9a1.7 1.7 0 0 0 1.5 1H21a2 2 0 1 1 0 4h-.1a1.7 1.7 0 0 0-1.5 1Z" /></g>
    <g v-else-if="name === 'keyboard'"><rect x="2" y="6" width="20" height="12" rx="2" /><path d="M6 10h.01 M10 10h.01 M14 10h.01 M18 10h.01 M6 14h.01 M18 14h.01 M9 14h6" /></g>
    <g v-else-if="name === 'compass'"><circle cx="12" cy="12" r="9" /><polygon points="15.5 8.5 13.8 13.8 8.5 15.5 10.2 10.2 15.5 8.5" /></g>
    <g v-else-if="name === 'heart'"><path d="M20.4 4.6a5.5 5.5 0 0 0-7.8 0L12 5.2l-.6-.6a5.5 5.5 0 0 0-7.8 7.8l.6.6L12 20.8l7.8-7.8.6-.6a5.5 5.5 0 0 0 0-7.8z" /></g>
    <g v-else-if="name === 'bookmark'"><path d="M19 21l-7-5-7 5V5a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2z" /></g>
    <g v-else-if="name === 'activity'"><polyline points="22 12 18 12 15 20 9 4 6 12 2 12" /></g>
    <g v-else-if="name === 'link'"><path d="M10 13a5 5 0 0 0 7.5.5l2.5-2.5a5 5 0 0 0-7.1-7.1l-1.4 1.4 M14 11a5 5 0 0 0-7.5-.5L4 13a5 5 0 0 0 7.1 7.1l1.4-1.4" /></g>
    <g v-else-if="name === 'undo'"><path d="M9 14 4 9l5-5" /><path d="M20 20v-7a4 4 0 0 0-4-4H4" /></g>
    <g v-else-if="name === 'inbox'"><polyline points="22 12 16 12 14 15 10 15 8 12 2 12" /><path d="M5.4 5.1 2 12v6a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-6l-3.4-6.9A2 2 0 0 0 16.8 4H7.2a2 2 0 0 0-1.8 1.1z" /></g>
    <g v-else-if="name === 'split'"><rect x="3" y="4" width="18" height="16" rx="2" /><path d="M12 4v16" /></g>
    <g v-else-if="name === 'cpu'"><rect x="6" y="6" width="12" height="12" rx="2" /><path d="M9 2v4 M15 2v4 M9 18v4 M15 18v4 M2 9h4 M2 15h4 M18 9h4 M18 15h4" /></g>
    <g v-else-if="name === 'brain'"><path d="M9.5 3a3.5 3.5 0 0 0-3.3 4.6A3.5 3.5 0 0 0 4 11a3.5 3.5 0 0 0 1.4 2.8A3.5 3.5 0 0 0 8.5 20H11V3z M14.5 3a3.5 3.5 0 0 1 3.3 4.6A3.5 3.5 0 0 1 20 11a3.5 3.5 0 0 1-1.4 2.8A3.5 3.5 0 0 1 15.5 20H13V3z" /></g>
    <g v-else-if="name === 'pause'"><rect x="6" y="4" width="4" height="16" rx="1" /><rect x="14" y="4" width="4" height="16" rx="1" /></g>
    <g v-else-if="name === 'chevron-up'"><path d="m18 15-6-6-6 6" /></g>
    <g v-else-if="name === 'chevron-down'"><path d="m6 9 6 6 6-6" /></g>
    <g v-else-if="name === 'send'"><path d="M22 2 11 13 M22 2l-7 20-4-9-9-4 20-7z" /></g>
    <g v-else-if="name === 'film'"><rect x="3" y="4" width="18" height="16" rx="2" /><path d="M7 4v16 M17 4v16 M3 12h18 M3 8h4 M3 16h4 M17 8h4 M17 16h4" /></g>
    <g v-else-if="name === 'sliders'"><path d="M4 21v-7 M4 10V3 M12 21v-9 M12 8V3 M20 21v-5 M20 12V3 M1 14h6 M9 8h6 M17 16h6" /></g>
    <g v-else-if="name === 'columns'"><rect x="3" y="4" width="18" height="16" rx="2" /><path d="M12 4v16 M7 9h2 M7 13h2 M15 9h2 M15 13h2" /></g>
    <g v-else-if="name === 'bell'"><path d="M18 8a6 6 0 0 0-12 0c0 7-3 9-3 9h18s-3-2-3-9 M13.73 21a2 2 0 0 1-3.46 0" /></g>
    <g v-else-if="name === 'flame'"><path d="M12 2c.5 3.5-2.5 5.5-2.5 8.5a3.5 3.5 0 0 0 7 0c0-1.5-.8-3-1.5-4 2.5 1.2 4 3.8 4 6.5a7 7 0 1 1-14 0c0-4 3-7 7-11Z" /></g>
    <g v-else-if="name === 'maximize'"><path d="M8 3H5a2 2 0 0 0-2 2v3 M21 8V5a2 2 0 0 0-2-2h-3 M3 16v3a2 2 0 0 0 2 2h3 M16 21h3a2 2 0 0 0 2-2v-3" /></g>
    <g v-else-if="name === 'minimize'"><path d="M4 14h6v6 M20 10h-6V4 M14 10l7-7 M3 21l7-7" /></g>
    <g v-else-if="name === 'volume'"><polygon points="11 5 6 9 2 9 2 15 6 15 11 19 11 5" /><path d="M15.5 8.5a5 5 0 0 1 0 7 M19 5a10 10 0 0 1 0 14" /></g>
    <g v-else-if="name === 'volume-mute'"><polygon points="11 5 6 9 2 9 2 15 6 15 11 19 11 5" /><path d="m23 9-6 6 M17 9l6 6" /></g>
    <g v-else-if="name === 'share'"><circle cx="18" cy="5" r="3" /><circle cx="6" cy="12" r="3" /><circle cx="18" cy="19" r="3" /><path d="m8.6 13.5 6.8 4 M15.4 6.5l-6.8 4" /></g>
    <g v-else-if="name === 'key'"><circle cx="7.5" cy="15.5" r="4.5" /><path d="m21 2-9.6 9.6 M15.5 7.5l3 3" /></g>
    <g v-else-if="name === 'user-check'"><path d="M16 21v-2a4 4 0 0 0-4-4H5a4 4 0 0 0-4 4v2" /><circle cx="8.5" cy="7" r="4" /><path d="m17 11 2 2 4-4" /></g>
  </svg>
</template>
