package dev.elide.truffledata;

/** Scoped adapter array. Every access must check its owner; owned containers reject this value. */
public interface BorrowedArray {
  int size();

  Object element(int index);

  DataArray snapshot();
}
