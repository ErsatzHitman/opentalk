package com.opentalk.android.audio

/** Hardware seam of the capture layer (Package 4). */
interface AudioSource

/** Production [AudioSource] over `AudioRecord` (Package 4). */
class AudioRecordSource : AudioSource
