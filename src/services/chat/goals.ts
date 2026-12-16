import type { Goal } from './types.js'
import type { RecordedTool } from '../api/types.js'

export const fromGoalResult = (result: RecordedTool): Goal | undefined => {
  if (result.isError || (result.name !== 'create_goal' && result.name !== 'update_goal')) {return}
  try {
    const { goal, activation } = JSON.parse(result.output)
    if (!goal || typeof goal.id !== 'string' || typeof goal.objective !== 'string' ||
      !Number.isSafeInteger(goal.revision) || !Number.isSafeInteger(goal.roundsStarted) ||
      !Number.isSafeInteger(goal.maxGoalRounds) || !['active', 'paused', 'blocked', 'complete'].includes(goal.phase) ||
      !['armed', 'disarmed'].includes(activation)) {return}
    return { ...goal, activation }
  } catch {
    return
  }
}

export function nextRound(goal: Goal): Goal {
  if (goal.phase !== 'active' || goal.activation !== 'armed') {return goal}
  if (goal.roundsStarted >= goal.maxGoalRounds) {
    return { ...goal, revision: goal.revision + 1, phase: 'blocked', activation: 'disarmed',
      blockedReason: { code: 'limit', message: 'Goal round limit reached.' } }
  }
  return { ...goal, roundsStarted: goal.roundsStarted + 1 }
}
