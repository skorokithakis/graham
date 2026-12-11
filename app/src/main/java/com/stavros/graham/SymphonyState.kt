package com.stavros.graham

/**
 * The states of the Symphony voice loop.
 *
 * They differ from [ConversationState] because the loop is a queue with an open-ended wait rather
 * than one request and one reply: Reading plays the clips of a ticket, and Waiting is the state the
 * loop sits in while it polls for the next reply.
 */
enum class SymphonyState {
    Idle,
    Reading,
    Listening,
    Confirming,
    Sending,
    Waiting,
}

// How long a recognised answer is held before it is sent, so that a misrecognised one can still be
// cancelled. It is a constant rather than a setting because the hold is a moment to catch a
// mistake, not a preference, and the screen draws its countdown from the same value.
const val ANSWER_HOLD_MILLIS = 3000L
