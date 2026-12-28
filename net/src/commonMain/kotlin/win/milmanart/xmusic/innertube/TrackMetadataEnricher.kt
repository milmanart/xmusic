package win.milmanart.xmusic.innertube

interface TrackMetadataEnricher {
    suspend fun enrich(song: Song): Song?
    suspend fun preview(artistId: String): TrackArtist?
}
