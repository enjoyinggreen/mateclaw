// @vitest-environment happy-dom
import { createApp } from 'vue'
import { createI18n } from 'vue-i18n'
import ElementPlus from 'element-plus'
import { afterEach, describe, expect, it } from 'vitest'
import PlanStepsPanel from '../PlanStepsPanel.vue'

let app: ReturnType<typeof createApp> | undefined

afterEach(() => {
  app?.unmount()
  document.body.innerHTML = ''
})

describe('PlanStepsPanel failed steps', () => {
  it('shows an interrupted step as failed without counting it as completed', () => {
    const host = document.createElement('div')
    document.body.appendChild(host)
    app = createApp(PlanStepsPanel, {
      isGenerating: false,
      plan: {
        planId: '42',
        steps: ['query data', 'summarize'],
        currentStep: 0,
        stepResults: [{ result: 'interrupted', status: 'failed' }],
      },
    })
    app.use(ElementPlus)
    app.use(createI18n({
      legacy: false,
      locale: 'en',
      messages: { en: { chat: {
        executionPlan: 'Execution plan',
        planDone: 'completed',
        detail: { viewDetail: 'View detail' },
      } } },
    }))
    app.mount(host)
    expect(host.querySelector('.plan-step')?.classList.contains('is-failed')).toBe(true)
    expect(host.querySelector('.plan-panel')?.classList.contains('is-done')).toBe(false)
    expect(host.querySelector('.plan-panel__progress')?.textContent).toContain('0/2')
  })
})
