package com.clinref.app.domain.pathways

/**
 * Pure Kotlin link resolver mapping `utdpathways.db` resource entries and HTML hrefs
 * strictly to native ClinRef destinations, info popups, graceful unavailable notices,
 * or blocked external states (zero external browser launches).
 */
class PathwayLinkResolver(
    private val hasTopic: (String) -> Boolean = { true },
    private val hasGraphic: (String) -> Boolean = { true },
    private val hasPathway: (String) -> Boolean = { true }
) {
    private val utdPathwayHrefRegex = Regex(
        """^utdpathway://(utd-[A-Za-z_]+)-(\d*)-([^#.]*)?(?:#([^.]+))?\.html$""",
        RegexOption.IGNORE_CASE
    )
    private val relativePathwayRegex = Regex("""^(\d+)\.html(?:#.*)?$""", RegexOption.IGNORE_CASE)
    private val uptodatePathwayUrlRegex = Regex("""^https?://(?:www\.)?uptodate\.com/pathway/(\d+)""", RegexOption.IGNORE_CASE)
    private val uptodateImageUrlRegex = Regex("""^https?://(?:www\.)?uptodate\.com/contents/image\?[^#]*imageKey=[^&#]*(?:%2F|/)(\d+)""", RegexOption.IGNORE_CASE)
    private val editorialHostRegex = Regex("""^https?://editorial\d*p/""", RegexOption.IGNORE_CASE)
    private val topicIdParamRegex = Regex("""[?&]TopicID=(\d+)""", RegexOption.IGNORE_CASE)
    private val bookmarkParamRegex = Regex("""[?&]Bookmark=([^&#]+)""", RegexOption.IGNORE_CASE)

    fun resolve(ref: PathwayLinkReference, document: PathwayDocument): PathwayLinkTarget {
        val label = ref.label.ifBlank { ref.href }
        val resId = ref.resourceId?.trim()?.takeIf { it.isNotEmpty() }
        if (resId != null) {
            val resource = document.resources[resId]
            if (resource != null) {
                return resolveResource(resource, label)
            }
            // Resource ID referenced in HTML but missing from document.resources (50 known cases):
            // try resolving the href directly before giving up.
            if (ref.href.isNotBlank()) {
                val fromHref = resolveHref(ref.href, label)
                if (fromHref !is PathwayLinkTarget.Unavailable) return fromHref
            }
            return PathwayLinkTarget.Unavailable(
                resourceRef = resId,
                reason = "Referenced resource ($resId) is not included in this pathway.",
                label = label
            )
        }
        return resolveHref(ref.href, label)
    }

    fun resolveResource(resource: PathwayResource, labelOverride: String = ""): PathwayLinkTarget {
        val plainTitle = PathwayHtmlSanitizer.stripToPlainText(resource.title)
        val label = labelOverride.ifBlank { plainTitle.ifBlank { resource.text } }
        val resId = resource.resourceId.ifBlank { resource.id }

        return when (resource.resourceType) {
            "infoPopup", "notification" -> {
                PathwayLinkTarget.InfoPopup(
                    resourceId = resId,
                    title = plainTitle.ifBlank { if (resource.resourceType == "notification") "Clinical Update" else "Information" },
                    htmlContent = resource.content.ifBlank { resource.text },
                    label = label
                )
            }
            "utd-Graphic" -> resolveGraphic(resource.contentId, label, resId)
            "utd-Pathway" -> resolvePathway(resource.contentId, label, resId)
            "utd-MED", "utd-DRG", "utd-PAT", "utd-Society_Guidelines", "utd-LabI" -> {
                // Edge case audited in base/120323.html: a utd-MED resource whose URL points to /pathway/120430.
                uptodatePathwayUrlRegex.find(resource.url)?.let { match ->
                    return resolvePathway(match.groupValues[1], label, resId)
                }
                val section = normalizeSection(resource.headingReferenceId)
                resolveTopic(resource.contentId, section, label, resource.url.ifBlank { resId })
            }
            "utd-authors", "section" -> PathwayLinkTarget.Unavailable(
                resourceRef = resId,
                reason = "This reference section is not available as a standalone link.",
                label = label
            )
            else -> {
                if (resource.url.isNotBlank()) resolveHref(resource.url, label)
                else PathwayLinkTarget.Unavailable(resId, "Unsupported resource type: ${resource.resourceType}", label)
            }
        }
    }

    fun resolveHref(rawHref: String, labelOverride: String = ""): PathwayLinkTarget {
        val href = rawHref.trim()
        val label = labelOverride.ifBlank { href }
        if (href.isEmpty()) {
            return PathwayLinkTarget.Unavailable("", "Empty link target.", label)
        }
        if (href.startsWith("utdpathway://infoPopup", ignoreCase = true)) {
            return PathwayLinkTarget.Unavailable(href, "Popup details are not available offline for this link.", label)
        }
        utdPathwayHrefRegex.matchEntire(href)?.let { m ->
            val type = m.groupValues[1]
            val id = m.groupValues[2].ifEmpty { null }
            val sec = normalizeSection(m.groupValues[4].ifEmpty { m.groupValues[3] })
            return when (type.lowercase()) {
                "utd-graphic" -> resolveGraphic(id, label, href)
                "utd-pathway" -> resolvePathway(id, label, href)
                "utd-med", "utd-drg", "utd-pat", "utd-society_guidelines", "utd-labi" ->
                    resolveTopic(id, sec, label, href)
                else -> PathwayLinkTarget.Unavailable(href, "Unsupported UpToDate pathway link type: $type", label)
            }
        }
        relativePathwayRegex.matchEntire(href)?.let { m ->
            return resolvePathway(m.groupValues[1], label, href)
        }
        uptodatePathwayUrlRegex.find(href)?.let { m ->
            return resolvePathway(m.groupValues[1], label, href)
        }
        uptodateImageUrlRegex.find(href)?.let { m ->
            return resolveGraphic(m.groupValues[1], label, href)
        }
        if (editorialHostRegex.containsMatchIn(href)) {
            val topicId = topicIdParamRegex.find(href)?.groupValues?.get(1)
            if (topicId != null) {
                val sec = normalizeSection(bookmarkParamRegex.find(href)?.groupValues?.get(1))
                return resolveTopic(topicId, sec, label, href)
            }
        }
        if (href.startsWith("http://", ignoreCase = true) || href.startsWith("https://", ignoreCase = true)) {
            return PathwayLinkTarget.BlockedExternal(url = href, label = label)
        }
        return PathwayLinkTarget.Unavailable(href, "Link target is not supported offline.", label)
    }

    private fun resolveTopic(topicId: String?, sectionId: String?, label: String, ref: String): PathwayLinkTarget {
        if (topicId.isNullOrBlank()) {
            return PathwayLinkTarget.Unavailable(ref, "Topic ID is missing.", label)
        }
        return if (hasTopic(topicId)) {
            PathwayLinkTarget.NativeTopic(topicId = topicId, sectionId = sectionId, label = label)
        } else {
            PathwayLinkTarget.Unavailable(
                resourceRef = topicId,
                reason = "Topic $topicId is not available in your local database.",
                label = label
            )
        }
    }

    private fun resolveGraphic(graphicId: String?, label: String, ref: String): PathwayLinkTarget {
        if (graphicId.isNullOrBlank()) {
            return PathwayLinkTarget.Unavailable(ref, "Graphic ID is missing.", label)
        }
        return if (hasGraphic(graphicId)) {
            PathwayLinkTarget.NativeGraphic(graphicId = graphicId, label = label)
        } else {
            PathwayLinkTarget.Unavailable(
                resourceRef = graphicId,
                reason = "Graphic $graphicId is not available in your local database.",
                label = label
            )
        }
    }

    private fun resolvePathway(pathwayId: String?, label: String, ref: String): PathwayLinkTarget {
        if (pathwayId.isNullOrBlank()) {
            return PathwayLinkTarget.Unavailable(ref, "Pathway ID is missing.", label)
        }
        return if (hasPathway(pathwayId)) {
            PathwayLinkTarget.NativePathway(pathwayId = pathwayId, label = label)
        } else {
            PathwayLinkTarget.Unavailable(
                resourceRef = pathwayId,
                reason = "Pathway $pathwayId is not available in utdpathways.db.",
                label = label
            )
        }
    }

    private fun normalizeSection(raw: String?): String? {
        val cleaned = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (cleaned.equals("H00", ignoreCase = true) || cleaned.equals("FULL", ignoreCase = true)) {
            null
        } else {
            cleaned
        }
    }
}
