import { createApp, defineComponent } from 'vue'
import { createI18n } from 'vue-i18n'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { ProviderInfo } from '@/types'
import { modelApi } from '@/api'
import { useProviderForm } from '../composables/useProviderForm'

vi.mock('@/api', () => ({
  modelApi: {
    updateProviderConfig: vi.fn(),
    createCustomProvider: vi.fn(),
  },
}))

const mountedApps: ReturnType<typeof createApp>[] = []

afterEach(() => {
  mountedApps.splice(0).forEach(app => app.unmount())
  vi.clearAllMocks()
})

describe('useProviderForm Copilot save behavior', () => {
  it('saves a runtime-authenticated provider without requiring or submitting an API key', async () => {
    const provider: ProviderInfo = {
      id: 'copilot',
      name: 'GitHub Copilot',
      chatModel: 'CopilotChatModel',
      authType: 'sdk-runtime',
      requireApiKey: false,
      models: [],
      extraModels: [],
      isCustom: false,
      isLocal: false,
      supportModelDiscovery: true,
      supportConnectionCheck: false,
      freezeUrl: true,
      configured: false,
      available: false,
    }
    let form: ReturnType<typeof useProviderForm> | undefined
    const app = createApp(defineComponent({
      setup() {
        form = useProviderForm({
          loadProviders: vi.fn().mockResolvedValue(undefined),
          loadActiveModel: vi.fn().mockResolvedValue(undefined),
        })
        return () => null
      },
    }))
    app.use(createI18n({ legacy: false, locale: 'en', messages: { en: {} } }))
    app.mount(document.createElement('div'))
    mountedApps.push(app)

    form!.openProviderConfigModal(provider)
    await form!.saveProvider()

    expect(modelApi.updateProviderConfig).toHaveBeenCalledWith('copilot', expect.objectContaining({
      apiKey: '',
      chatModel: 'CopilotChatModel',
      requireApiKey: false,
    }))
  })
})
