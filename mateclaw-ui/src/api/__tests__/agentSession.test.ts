import { afterEach, expect, it, vi } from 'vitest'
import { agentApi, http } from '@/api'

afterEach(() => vi.restoreAllMocks())

it('renews the requested agent session without losing large id precision', () => {
  const post = vi.spyOn(http, 'post').mockResolvedValue({} as never)
  agentApi.renewCopilotSession('9007199254740993')
  expect(post).toHaveBeenCalledWith('/agents/9007199254740993/copilot-session/renew')
})
