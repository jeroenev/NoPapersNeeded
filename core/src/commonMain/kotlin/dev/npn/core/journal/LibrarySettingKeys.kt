package dev.npn.core.journal

/**
 * Setting keys of the library behaviour that lives in its journal: every synced library setting is
 * listed here, but for the field registry's seed marker ([dev.npn.core.model.FieldKeys.SEEDED_SETTING]).
 * They are wire strings, never to be renamed.
 */
internal object LibrarySettingKeys {
    /** The review workflow, as a [dev.npn.core.model.ReviewMode.wire] value. */
    const val REVIEW_MODE = "reviewMode"

    /** Each saved view is the setting of this prefix and its id, its JSON the value. */
    const val SAVED_VIEW_PREFIX = "savedView:"

    /**
     * Each tag the user created is kept listed, documents carry it or not, by the setting of this
     * prefix and its name, `1` for kept ([TagRetention]).
     */
    const val KEPT_TAG_PREFIX = "npn.kept-tag/"

    const val STORAGE_PATH_TEMPLATE = "storagePathTemplate"
    const val STORAGE_PATH_ENABLED = "storagePathEnabled"

    /** The whole rule list as one [dev.npn.core.rules.AutoMatchRuleJson] value; the rules table caches it. */
    const val AUTO_MATCH_RULES = "autoMatchRules"

    /** Days the trash keeps a document, as a decimal number. */
    const val TRASH_RETENTION_DAYS = "trashRetentionDays"

    /**
     * A device retired from the library is the setting of this prefix and its device id, set to when
     * (epoch millis): the trash purge no longer waits for its acknowledgment ([dev.npn.core.app.CausalPurge]).
     */
    const val DEVICE_RETIRED_PREFIX = "device.retired."

    /**
     * The one IMAP account email import reads, as earlier builds stored it: one
     * [dev.npn.core.mail.MailAccountJson] value. Read only for a field that has no setting of its
     * own below; never written again.
     */
    const val MAIL_ACCOUNT = "mailAccount"

    /*
     * The account one field per setting, so that two devices changing different fields at once both
     * keep their change (each setting is last-writer-wins on its own). New keys under the existing
     * `setting-set` op, not a new journal op: a build that does not know them leaves them alone.
     * Read and written by [dev.npn.core.app.MailAccountSettings].
     */
    const val MAIL_HOST = "mailHost"
    const val MAIL_PORT = "mailPort"
    const val MAIL_SECURITY = "mailSecurity"
    const val MAIL_USERNAME = "mailUsername"
    const val MAIL_FOLDER = "mailFolder"
    const val MAIL_POLL_MINUTES = "mailPollMinutes"

    /** The filters as one JSON list: they are edited as a list, and a list has no per-item identity. */
    const val MAIL_FILTERS = "mailFilters"
    const val MAIL_POST_ACTION = "mailPostAction"
    const val MAIL_MOVE_TO = "mailMoveToFolder"
    const val MAIL_SAVE_PDF = "mailSaveEmailAsPdf"
    const val MAIL_START_FROM = "mailStartFrom"

    /**
     * Whether imports read embedded e-invoices into the e-invoice fields, `true` or `false`; absent
     * until the library decides ([dev.npn.core.app.FieldRegistry.eInvoiceFields] says what that means).
     */
    const val EINVOICE_FIELDS = "eInvoiceFields"

    /** Whether this library's reminders are on. */
    const val REMINDER_ENABLED = "reminderEnabled"

    /** The watched DATE field keys, comma-separated; empty when none is chosen. */
    const val REMINDER_FIELDS = "reminderFields"

    /** How many days before a due date the notification window opens, as a decimal number. */
    const val REMINDER_LEAD_DAYS = "reminderLeadDays"

    /**
     * A reminder marked done: this prefix, the document id, `:` and the watched field's key; the
     * value is the due date it was marked done for, so a new date on the same field is due again. A
     * cleared one (null) is not done. Older builds wrote a `reminderTime` setting too, now ignored:
     * the daily check runs at a fixed morning time.
     */
    const val REMINDER_DONE_PREFIX = "reminderDone:"
}
