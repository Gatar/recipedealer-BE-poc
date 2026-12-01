package com.gatar.recipedealer.transcription;

import java.io.IOException;

import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.gatar.recipedealer.auth.DevicePrincipal;
import com.gatar.recipedealer.web.ApiException;

/** Speech-to-text of a social video's audio, so the recipe spoken in a reel reaches the capture's text. */
@RestController
public class TranscriptionController {

    private final TranscriptionService transcriptions;

    public TranscriptionController(TranscriptionService transcriptions) {
        this.transcriptions = transcriptions;
    }

    @PostMapping(path = "/v1/transcriptions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public TranscriptionService.Transcript transcribe(@RequestPart(name = "audio", required = false) MultipartFile audio,
                                                      @RequestParam(name = "language", required = false) String language,
                                                      @AuthenticationPrincipal DevicePrincipal device) throws IOException {
        if (audio == null) {
            throw ApiException.badRequest("part 'audio' is required");
        }
        return transcriptions.transcribe(device.householdId(), audio.getBytes(), audio.getOriginalFilename(),
                audio.getContentType(), language == null || language.isBlank() ? null : language);
    }
}
