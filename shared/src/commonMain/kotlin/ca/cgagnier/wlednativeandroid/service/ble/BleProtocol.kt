package ca.cgagnier.wlednativeandroid.service.ble

/**
 * Constants of the WLED BLE usermod protocol (firmware `usermods/BLE/`, `ble_characteristics.h`).
 *
 * The board offers two characteristics:
 * - **SI** (Notify): the `/ws` equivalent. State + info (`{"state","info"}`, as `GET /json/si` returns) after every
 *   change.
 * - **Request** (Write and Write without response, encrypted, + Notify): write `GET <path>[ <etag>]`, or
 *   `POST <path>` with the body on the next line; the answer is notified.
 *
 * Every answer or push is one message, split into notifications (chunks):
 * ```
 * first chunk:  [flags][status u16 LE][body length u32 LE][body ...]
 * other chunks: [flags][body ...]
 * ```
 * With [FLAG_META] on the first chunk, the body starts with header lines (`Name: value\n`, e.g. `ETag`,
 * `Content-Type`, `Content-Encoding`), ended by an empty line; the declared length includes them.
 *
 * A request longer than one write ([MAX_WRITE_LENGTH], or less if the phone allows less) is written in the same
 * chunks, with status 0; shorter ones as plain text.
 *
 * The board writes a firmware update (`POST /update`) to flash while it arrives: the phone sends the first write, then
 * waits for [STATUS_CONTINUE] messages. Their body says up to which byte of the request it may send by now. Any other
 * status is the final answer, also before the end.
 */
object BleProtocol {
    const val SERVICE_UUID = "47c08578-33a2-490b-b15c-2917f9874268"
    const val SI_CHARACTERISTIC_UUID = "47c08578-33a2-490b-b15c-2917f9874b04"
    const val REQUEST_CHARACTERISTIC_UUID = "47c08578-33a2-490b-b15c-2917f9874b05"

    /** MTU to request on Android after every connect; the link falls back to 23 otherwise. */
    const val PREFERRED_MTU = 517

    /**
     * Longest write. The board accepts 512 bytes, but these fill two radio packets exactly (2 x 251 bytes, minus 7 for
     * the protocol headers); 512 would need a third, nearly empty one.
     */
    const val MAX_WRITE_LENGTH = 495

    const val FLAG_FIRST = 0x80
    const val FLAG_LAST = 0x40

    /** First chunk only: the body starts with header lines (web pages). */
    const val FLAG_META = 0x20

    /** Flags (1) + status (2) + body length (4). */
    const val FIRST_CHUNK_HEADER_LENGTH = 7

    /** Upper bound for a declared body length; anything larger is treated as corrupt. */
    const val MAX_MESSAGE_LENGTH = 1024 * 1024

    /** Firmware update: more may be sent. */
    const val STATUS_CONTINUE = 100
    const val STATUS_OK = 200

    /** The copy with the ETag sent in the request is still current: header lines only, no content. */
    const val STATUS_NOT_MODIFIED = 304
    const val STATUS_BAD_REQUEST = 400
    const val STATUS_NOT_FOUND = 404
    const val STATUS_METHOD_NOT_ALLOWED = 405
    const val STATUS_BUSY = 503
}
