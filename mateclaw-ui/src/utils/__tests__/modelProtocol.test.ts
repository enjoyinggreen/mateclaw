import { describe, expect, it } from 'vitest'
import { chatModelToProtocol, protocolToChatModel } from '../modelProtocol'

describe('Copilot native provider protocol mapping', () => {
  it('maps copilot-native to CopilotChatModel', () => {
    expect(protocolToChatModel('copilot-native')).toBe('CopilotChatModel')
  })

  it('maps CopilotChatModel back to copilot-native', () => {
    expect(chatModelToProtocol('CopilotChatModel')).toBe('copilot-native')
  })
})
