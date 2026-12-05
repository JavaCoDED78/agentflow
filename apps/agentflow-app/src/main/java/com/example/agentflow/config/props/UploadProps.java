package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Document-upload limits (S10-03). Bound from {@code agentflow.upload.*}. These are the
 * accept/bound checks that run <b>before</b> a single byte is written to object storage and before
 * a single metadata row is committed (the {@code S10-03} acceptance: an oversized or unsupported
 * file is rejected without leaving a dangling metadata row or object). They live in configuration,
 * not in code, following the rule that budgets and limits are configured, and they are validated at
 * startup so a nonsensical limit fails boot rather than silently accepting everything.
 *
 * <p>Three independent bounds:
 *
 * <ul>
 *   <li><b>max-bytes</b> &mdash; the maximum upload payload size; a larger payload is rejected.
 *   <li><b>max-filename-length</b> &mdash; the maximum length of the sanitised client filename that
 *       is stored on the {@code documents} row; the filename is server-sanitised (no path, no
 *       traversal) so it can never become an object path (invariant 1 / {@code S10-04}).
 *   <li><b>max-media-duration-seconds</b> &mdash; the maximum decoded duration, in seconds, of a
 *       media upload (currently {@code audio/wav}); longer media is rejected. Non-media types are
 *       never duration-checked.
 * </ul>
 */
@Validated
public record UploadProps(
    /** Maximum upload payload size in bytes. Default 10 MiB; at least 1, a value below 1 fails. */
    @DefaultValue("10485760")
        @Min(value = 1, message = "agentflow.upload.max-bytes must be at least 1")
        int maxBytes,

    /** Maximum length of the sanitised filename stored on the document row. Default 255. */
    @DefaultValue("255")
        @Min(value = 1, message = "agentflow.upload.max-filename-length must be at least 1")
        int maxFileNameLength,

    /**
     * Maximum decoded duration, in seconds, of a media upload before it is rejected. Default 300 (5
     * minutes); at least 1, a value below 1 fails. Only applies to content types flagged as media
     * (currently {@code audio/wav}); static document types are never duration-checked.
     */
    @DefaultValue("300")
        @Min(value = 1, message = "agentflow.upload.max-media-duration-seconds must be at least 1")
        int maxMediaDurationSeconds) {

  /**
   * @return the maximum upload payload size in bytes (default {@code 10485760}, 10 MiB)
   */
  public int getMaxBytes() {
    return maxBytes();
  }

  /**
   * @return the maximum sanitised filename length (default {@code 255})
   */
  public int getMaxFileNameLength() {
    return maxFileNameLength();
  }

  /**
   * @return the maximum media upload duration in seconds (default {@code 300}, 5 minutes)
   */
  public int getMaxMediaDurationSeconds() {
    return maxMediaDurationSeconds();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static UploadProps defaults() {
    return new UploadProps(10 * 1024 * 1024, 255, 300);
  }

  /**
   * @return a copy of this instance with maxBytes replaced by the given value
   */
  public UploadProps withMaxBytes(int maxBytes) {
    return new UploadProps(maxBytes, maxFileNameLength, maxMediaDurationSeconds);
  }

  /**
   * @return a copy of this instance with maxFileNameLength replaced by the given value
   */
  public UploadProps withMaxFileNameLength(int maxFileNameLength) {
    return new UploadProps(maxBytes, maxFileNameLength, maxMediaDurationSeconds);
  }

  /**
   * @return a copy of this instance with maxMediaDurationSeconds replaced by the given value
   */
  public UploadProps withMaxMediaDurationSeconds(int maxMediaDurationSeconds) {
    return new UploadProps(maxBytes, maxFileNameLength, maxMediaDurationSeconds);
  }
}
