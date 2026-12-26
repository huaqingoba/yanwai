package dev.jev.wechatmood.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsImageCandidatePolicyTest {
    @Test fun acceptsTimelineSinglePhotoAndNineGridCellsAtThreshold() {
        assertTrue(MomentsImageCandidatePolicy.accepts("MaskImageView", "jc5", "图片", 128f, 228f))
        assertTrue(MomentsImageCandidatePolicy.accepts("MaskImageView", "jc5", "图片", 72f, 72f))
    }

    @Test fun acceptsLivePhotoWrapperForAnUndersizedMaskedChild() {
        assertTrue(MomentsImageCandidatePolicy.acceptsLivePhotoWrapper(
            "com.tencent.mm.plugin.sns.ui.MaskImageWithLivePhotoTagView", "n96", "", 128f, 228f,
        ))
        assertFalse(MomentsImageCandidatePolicy.accepts("MaskImageView", "jc5", "", 18f, 18f))
    }

    @Test fun rejectsInvisibleVideoCoverAndDecorativePostImages() {
        assertFalse(MomentsImageCandidatePolicy.accepts("MaskImageView", "hc1", "", 160f, 160f, visible = false))
        assertFalse(MomentsImageCandidatePolicy.accepts("android.widget.ImageView", "ic_like", "", 24f, 24f))
        assertFalse(MomentsImageCandidatePolicy.accepts("SnsAvatarImageView", "n9a", "", 120f, 120f))
        assertFalse(MomentsImageCandidatePolicy.accepts("ImageButton", "comment_icon", "点赞", 96f, 96f))
    }

    @Test fun acceptsInvisibleDescribedVideoCoverAsPostPhoto() {
        assertTrue(MomentsImageCandidatePolicy.accepts("MaskImageView", "hc1", "\u56fe\u7247", 578f, 769f,
            visible = false, insideVideo = true))
        assertFalse(MomentsImageCandidatePolicy.accepts("MaskImageView", "hc1", "\u56fe\u7247", 578f, 769f,
            visible = false))
    }

    @Test fun rejectsTransparentAndGoneVideoPosterViews() {
        assertFalse(MomentsImageCandidatePolicy.accepts("ImageView", "p13", "", 136f, 136f, alpha = 0f))
        assertFalse(MomentsImageCandidatePolicy.accepts("ImageView", "p0l", "", 578f, 769f,
            visible = false, insideVideo = true, gone = true))
    }

    @Test fun knownPostMediaAndVideoCoversAreRejectedBeforeCommentPhotoChecks() {
        listOf("MaskImageView" to "jc5", "MaskImageWithLivePhotoTagView" to "n96",
            "MaskImageView" to "video_cover", "android.widget.ImageView" to "comment_photo").forEach { (type, id) ->
            assertFalse(MomentsCommentImagePolicy.accepts(type, id, "图片", 128f, 228f, isPostMedia = true))
            assertTrue(MomentsCommentImagePolicy.rejectionReason(type, id, "图片", 128f, 228f,
                isPostMedia = true) == "post_media")
        }
    }

    @Test fun commentImagePolicyRejectsAvatarsIconsAndSmallArrows() {
        assertFalse(MomentsCommentImagePolicy.accepts("SnsAvatarImageView", "avatar", "", 40f, 40f))
        assertFalse(MomentsCommentImagePolicy.accepts("ImageButton", "like_icon", "点赞", 32f, 32f))
        assertFalse(MomentsCommentImagePolicy.accepts("ImageView", "arrow_small", "", 20f, 20f))
        assertFalse(MomentsCommentImagePolicy.accepts("android.widget.ImageView", "comment_photo", "", 15f, 20f))
        assertTrue(MomentsCommentImagePolicy.accepts("android.widget.ImageView", "comment_photo", "", 16f, 20f))
        assertTrue(MomentsCommentImagePolicy.accepts("com.tencent.mm.ui.PhotoSurface", "p2", "", 18f, 22f))
        assertTrue(MomentsCommentImagePolicy.accepts("MaskImageView", "comment_photo", "图片", 48f, 60f))
        assertTrue(MomentsCommentImagePolicy.accepts("ImageButton", "p2", "图片", 40f, 40f))
        assertTrue(MomentsCommentImagePolicy.accepts("ImageButton", "comment_image", "评论图片", 40f, 40f))
        assertFalse(MomentsCommentImagePolicy.accepts("MaskImageView", "jc5", "", 128f, 128f,
            isPostMedia = true))
    }
}
