package dev.stash.api.routing;

/** The S3 operations the router can recognise. Anything else is UNKNOWN (answered with 501). */
public enum Action {
    LIST_BUCKETS("ListBuckets"),
    HEAD_BUCKET("HeadBucket"),
    CREATE_BUCKET("CreateBucket"),
    DELETE_BUCKET("DeleteBucket"),
    LIST_OBJECTS("ListObjectsV2"),
    PUT_OBJECT("PutObject"),
    GET_OBJECT("GetObject"),
    HEAD_OBJECT("HeadObject"),
    DELETE_OBJECT("DeleteObject"),
    CREATE_MULTIPART("CreateMultipartUpload"),
    UPLOAD_PART("UploadPart"),
    COMPLETE_MULTIPART("CompleteMultipartUpload"),
    ABORT_MULTIPART("AbortMultipartUpload"),
    LIST_PARTS("ListParts"),
    UNKNOWN("Unknown");

    /** The operation's name in the S3 API docs, used in messages and logs. */
    public final String s3Name;

    Action(String s3Name) {
        this.s3Name = s3Name;
    }
}
