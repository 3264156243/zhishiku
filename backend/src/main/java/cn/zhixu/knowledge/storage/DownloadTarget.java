package cn.zhixu.knowledge.storage;

import java.io.IOException;
import java.io.OutputStream;

/** Begins a synchronous response only after access and original integrity checks pass. */
@FunctionalInterface
public interface DownloadTarget {
  OutputStream begin(String filename, long length) throws IOException;
}
