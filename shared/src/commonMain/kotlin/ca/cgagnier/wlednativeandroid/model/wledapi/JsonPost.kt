package ca.cgagnier.wlednativeandroid.model.wledapi

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class JsonPost(
    @SerialName("on") val isOn: Boolean? = null,
    @SerialName("bri") val brightness: Int? = null,
    // Applies the preset with this id
    @SerialName("ps") val presetId: Int? = null,
    @SerialName("seg") val segments: List<SegmentPost>? = null,
    @SerialName("nl") val nightlight: NightlightPost? = null,

    // "v" will make the post request return the current state of the device
    // So we can also update the UI while setting values
    @SerialName("v") val verbose: Boolean = true,
)

/** Changes to one segment; fields left null stay as they are. */
@Serializable
data class SegmentPost(
    @SerialName("id") val id: Int = 0,
    @SerialName("col") val colors: List<List<Int>>? = null,
    @SerialName("fx") val effect: Int? = null,
    @SerialName("pal") val palette: Int? = null,
)

/** Changes to the nightlight timer. */
@Serializable
data class NightlightPost(@SerialName("on") val isOn: Boolean? = null)
