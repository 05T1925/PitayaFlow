import {defineAsyncComponent, h} from 'vue';

const LoadError = {
  setup() {
    return () => h('section', {class: 'panel state-block', role: 'alert'}, [
      h('p', '模块加载失败，可能是版本更新或网络中断。'),
      h('button', {
        class: 'btn btn-primary btn-sm',
        type: 'button',
        onClick: () => window.location.reload(),
      }, '重新加载页面'),
    ]);
  },
};

export function lazyPanel(loader) {
  return defineAsyncComponent({loader, delay: 120, timeout: 20000, errorComponent: LoadError});
}
