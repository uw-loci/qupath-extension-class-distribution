# Class Distribution developer glossary

One name per concept in new code, comments and docs. The project-wide rules are in
`agents/extension-team/shared/NAMING_AND_CONCEPTS.md` (QPSC monorepo); this file adds the terms
specific to this extension and lists the names that must not change. Everything below was read
from the code; when the code changes, change this file in the same commit.

## Terms

| Concept | Use | Where |
|---|---|---|
| Contribution | what one annotation adds to its class: its area in pixels, or for a line or polyline its length times `polylineWidthPx` | `core/ContributionCalculator` |
| Labeled detections | how many detections each class would label given the current training annotations, as QuPath's object classifier command counts them | `core/DetectionLabelCalculator` |
| Over- / under-represented | a class whose share is above or below the highlight threshold | `core/HighlightEvaluator` |
| Cache | per-image results kept for the project tabs, refreshed by a background poll | `ProjectAnnotationCache`, `DetectionTrainingCache` |
| Poll | the background read of every project image that fills a cache | same classes |
| Open image | the image in the viewer; it is recomputed live from the viewer's hierarchy | `ui/ClassDistributionDialog` |
| Dirty banner | the notice that the open image has unsaved changes, so the chart shows something not yet on disk | `ui/DirtyBanner` |
| All images grid | the tab with one small chart per cached project image | `ui/ProjectGridPane`, `ui/MiniChartPane` |

## Look-alikes that stay separate

| Pair | Difference |
|---|---|
| annotation window / detection window | `ClassDistributionDialog` charts annotation contributions; `DetectionTrainingDialog` charts labeled detections. Same layout, different numbers |
| open image / cached image | the open image is read from the viewer on every hierarchy change; every other image comes from the cache filled by the poll |

## Never change

Contracts with saved preferences and saved window positions. Add to them; do not rename or
remove.

- **Preference keys**, all in `preferences/ClassDistributionPreferences` with the prefix
  `classdistribution.`: `polylineWidthPx`, `highlightRatio`, `showSliceLabels`,
  `lastImageTypeFilter`, `overColorHex`, `underColorHex`, `advancedSectionExpanded`,
  `sideBySide`, `splitMultiPart`, `gridThumbnailSize`, `dialogX`, `dialogY`, `dialogWidth`,
  `dialogHeight`.
- **Window titles** `Class Distribution` and `Detection Training Distribution` (keys
  `dialog.title` and `dialog.titleDetections` in `strings.properties`): saved window positions
  are keyed on the title.

There is no scripting API class and no exported file. The only write is the Save button of the
dirty banner, which saves the open image through `ProjectImageEntry.saveImageData`.
