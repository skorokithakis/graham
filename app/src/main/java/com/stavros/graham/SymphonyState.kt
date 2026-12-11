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
    Sending,
    Waiting,
}
