package veeci.practicing.rts.identity.application

import veeci.practicing.rts.identity.application.port.out.IdentityEventOutbox
import veeci.practicing.rts.identity.application.port.out.UserRepository
import veeci.practicing.rts.identity.domain.User
import veeci.practicing.rts.identity.domain.event.DriverAccountChanged
import veeci.practicing.rts.platform.db.TransactionRunner
import veeci.practicing.rts.platform.security.ProviderUsers
import veeci.practicing.rts.shared.Actor
import veeci.practicing.rts.shared.Role
import java.time.Clock
import java.util.Collections
import kotlin.time.toKotlinInstant

/**
 * Writes the `users` row of a person who logged in through the identity provider, the first time the server sees
 * them, and again when their role changes there. A new or newly promoted driver also gets a [DriverAccountChanged]
 * event, as [DevTokenService] sends one, so that the fleet view learns the name.
 *
 * The row keeps the name the token gave on that first request: a later rename in the provider does not reach it.
 */
class ProviderUserService(
    private val users: UserRepository,
    private val transactions: TransactionRunner,
    private val events: IdentityEventOutbox,
    private val clock: Clock,
) : ProviderUsers {
    // Actors this instance has already stored, so a repeat request costs no database call. Losing it (a restart, an
    // eviction) only costs one more look-up. shortcut: per instance and capped at KNOWN_ACTORS; share it in Redis if
    // the look-ups ever show in the capacity tests.
    private val known: MutableSet<Actor> =
        Collections.synchronizedSet(
            Collections.newSetFromMap(
                object : LinkedHashMap<Actor, Boolean>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
                    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Actor, Boolean>) = size > KNOWN_ACTORS
                },
            ),
        )

    override suspend fun seen(
        actor: Actor,
        displayName: String?,
    ) {
        if (actor in known) return
        transactions.inTransaction {
            val stored = users.find(actor.userId)
            if (stored?.role != actor.role) {
                val name = stored?.displayName ?: nameFrom(displayName, actor)
                users.save(User(actor.userId, name, actor.role))
                if (actor.role == Role.DRIVER) {
                    // Saving keeps a disabled account disabled, so the event reads the stored row back.
                    val saved = checkNotNull(users.find(actor.userId))
                    events.add(
                        DriverAccountChanged(
                            actor.userId.value,
                            saved.displayName,
                            saved.disabled == null,
                            clock.instant().toKotlinInstant(),
                        ),
                    )
                }
            }
        }
        known += actor
    }

    private fun nameFrom(
        displayName: String?,
        actor: Actor,
    ): String =
        displayName?.take(User.MAX_NAME_LENGTH)?.takeIf { it.isNotBlank() }
            ?: "${actor.role.name.lowercase()}-${actor.userId.value.toString().substringBefore('-')}"

    private companion object {
        const val KNOWN_ACTORS = 10_000
        const val INITIAL_CAPACITY = 256
        const val LOAD_FACTOR = 0.75f
    }
}
