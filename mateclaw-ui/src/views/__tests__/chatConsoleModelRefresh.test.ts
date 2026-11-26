// @vitest-environment happy-dom
import { createApp, defineComponent, h, KeepAlive, nextTick, ref } from 'vue'
import { createPinia } from 'pinia'
import { createI18n } from 'vue-i18n'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ElIcon } from 'element-plus/es/components/icon/index'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import ChatConsole from '../ChatConsole.vue'
import { useWorkspaceStore } from '@/stores/useWorkspaceStore'
import zhCN from '@/i18n/locales/zh-CN'
import type { ModelConfig, ProviderInfo } from '@/types'

const server = vi.hoisted(() => ({
  configured: false,
  model: 'gpt-test',
  otherName: 'Other Model',
}))

vi.mock('@/api/index', async (importOriginal) => {
  const original = await importOriginal<typeof import('@/api/index')>()
  const models = (): ModelConfig[] => server.configured ? [
    { id: '1', name: 'GPT Test', provider: 'copilot', modelName: 'gpt-test', enabled: true, isDefault: server.model === 'gpt-test' },
    { id: '2', name: server.otherName, provider: 'copilot', modelName: 'other-model', enabled: true, isDefault: server.model === 'other-model' },
  ] : []
  const providers = (): ProviderInfo[] => server.configured ? [{
    id: 'copilot',
    name: 'GitHub Copilot',
    chatModel: 'CopilotChatModel',
    authType: 'sdk-runtime',
    models: [],
    extraModels: models().map(model => ({ id: model.modelName, name: model.name })),
    isCustom: false,
    isLocal: false,
    supportModelDiscovery: true,
    supportConnectionCheck: false,
    freezeUrl: true,
    requireApiKey: false,
    configured: true,
    available: true,
    enabled: true,
    liveness: 'LIVE',
  }] : []
  return {
    ...original,
    agentApi: { ...original.agentApi, list: async () => ({ data: [] }) },
    conversationApi: { ...original.conversationApi, list: async () => ({ data: [] }) },
    modelApi: {
      ...original.modelApi,
      getDefault: async () => {
        if (!server.configured) throw new Error('No configured provider')
        return { data: models().find(model => model.isDefault) || null }
      },
      getActive: async () => ({
        data: { activeLlm: server.configured ? { providerId: 'copilot', model: server.model } : null },
      }),
      listEnabled: async () => ({ data: models() }),
      listProviders: async () => ({ data: providers() }),
    },
  }
})

vi.mock('@/composables/useEChartsRenderer', () => ({
  useEChartsRenderer: () => ({ startObserving: () => {}, dispose: () => {} }),
}))
vi.mock('@/composables/useKatexRenderer', () => ({
  useKatexRenderer: () => ({ startObserving: () => {}, dispose: () => {} }),
}))
vi.mock('@/composables/useMermaidRenderer', () => ({
  useMermaidRenderer: () => ({ startObserving: () => {}, dispose: () => {} }),
  handleMermaidDownload: () => false,
}))
vi.mock('@/composables/useMcToast', () => ({
  mcToast: { error: () => {}, success: () => {}, warning: () => {} },
}))

const apps: Array<ReturnType<typeof createApp>> = []

async function mountCachedChat() {
  const visible = ref(true)
  const host = document.createElement('div')
  document.body.appendChild(host)
  const pinia = createPinia()
  const workspace = useWorkspaceStore(pinia)
  workspace.workspaces = [{ id: 'default', name: 'Default', slug: 'default', isGlobalAdmin: true }]
  workspace.currentWorkspaceId = 'default'
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/chat', component: defineComponent({ render: () => null }) }],
  })
  await router.push('/chat')
  const app = createApp({
    setup: () => () => h(KeepAlive, null, {
      default: () => visible.value ? h(ChatConsole) : h('div', 'Settings'),
    }),
  })
  app.use(pinia)
  app.use(router)
  app.component('ElIcon', ElIcon)
  app.use(createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zhCN } }))
  app.mount(host)
  apps.push(app)
  return { host, visible }
}

describe('cached chat model configuration', () => {
  beforeEach(() => {
    server.configured = false
    server.model = 'gpt-test'
    server.otherName = 'Other Model'
    vi.useFakeTimers()
    localStorage.clear()
  })

  afterEach(() => {
    apps.splice(0).forEach(app => app.unmount())
    document.body.innerHTML = ''
    vi.clearAllTimers()
    vi.useRealTimers()
  })

  it('loads newly configured Copilot models and removes the blocker when returning from settings', async () => {
    const { host, visible } = await mountCachedChat()
    await vi.waitFor(() => expect(host.querySelector('.model-prompt')).not.toBeNull())
    visible.value = false
    await nextTick()
    server.configured = true
    visible.value = true
    await nextTick()

    await vi.waitFor(() => {
      expect(host.querySelector('.model-select-trigger')?.textContent).toContain('GPT Test')
      expect(host.querySelector('.model-prompt')).toBeNull()
    })
    host.querySelector<HTMLButtonElement>('.model-select-trigger')!.click()
    await nextTick()
    expect(document.querySelector('.model-dropdown')?.textContent).toContain('Other Model')
  })

  it('preserves a manually selected chat model when refreshing the server default', async () => {
    server.configured = true
    const { host, visible } = await mountCachedChat()
    await vi.waitFor(() => expect(host.querySelector('.model-select-trigger')?.textContent).toContain('GPT Test'))
    host.querySelector<HTMLButtonElement>('.model-select-trigger')!.click()
    await nextTick()
    const other = [...document.querySelectorAll<HTMLElement>('.model-dropdown-item')]
      .find(item => item.textContent?.includes('Other Model'))!
    other.click()
    await nextTick()
    expect(host.querySelector('.model-select-trigger')?.textContent).toContain('Other Model')
    visible.value = false
    await nextTick()
    server.otherName = 'Other Model Refreshed'
    visible.value = true
    await nextTick()
    await vi.waitFor(() => expect(host.querySelector('.model-select-trigger')?.textContent).toContain('Other Model Refreshed'))
  })
})
