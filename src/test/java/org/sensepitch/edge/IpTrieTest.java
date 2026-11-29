package org.sensepitch.edge;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;

/// @author Jens Wilke
public class IpTrieTest {

  @Test
  public void test() throws UnknownHostException {
    IpTrieWrapper trie = new IpTrieWrapper();
    trie.insert("66.249.77.64/27", "google");
    trie.insert("127.0.0.1/8", "local");
    trie.insert("127.0.0.1/32", "localhost");
    List<String> labels = trie.find("66.249.77.64");
    Assertions.assertThat(trie.find("66.249.77.63")).isNull();
    Assertions.assertThat(trie.find("66.249.77.64")).isNotNull().first().isEqualTo("google");
    Assertions.assertThat(trie.find("66.249.77.69")).isNotNull().first().isEqualTo("google");
    Assertions.assertThat(trie.find("127.0.0.1")).isNotNull().hasSize(2);
  }

  /// An address range published in two crawler lists keeps the labels of both
  @Test
  public void samePrefixInTwoListsKeepsBothLabels() throws UnknownHostException {
    IpTrieWrapper trie = new IpTrieWrapper();
    trie.insert("66.249.64.0/19", "crawler/google/googlebot");
    trie.insert("66.249.64.0/19", "crawler/google/special");
    Assertions.assertThat(trie.find("66.249.64.1"))
        .containsExactly("crawler/google/googlebot", "crawler/google/special");
  }

  /// The node count, a diagnostic of the size of the lookup: a root per address family plus one
  /// node per prefix bit; a prefix inside an inserted one adds only the bits below it
  @Test
  public void nodeCountGrowsByPrefixBits() {
    TrieIpLabelLookup lookup = new TrieIpLabelLookup();
    Assertions.assertThat(lookup.getNodeCount()).isEqualTo(2);
    lookup.insertIpv4("10.0.0.0/8", "a");
    lookup.insertIpv4("10.1.0.0/16", "b");
    lookup.insertIpv6("2001:db8::/32", "c");
    Assertions.assertThat(lookup.getIpv4LookupStructure().getNodeCount()).isEqualTo(1 + 16);
    Assertions.assertThat(lookup.getIpv6LookupStructure().getNodeCount()).isEqualTo(1 + 32);
    Assertions.assertThat(lookup.getNodeCount()).isEqualTo(17 + 33);
  }

  static class IpTrieWrapper implements AnyVersionIpLookup {
    IpTrie trie = new IpTrie();

    @Override
    public void insert(String cidrStr, String label) {
      trie.insert(cidrStr, label);
    }

    public List<String> find(String address) throws UnknownHostException {
      return findLabelMatching(InetAddress.getByName(address).getAddress());
    }

    @Override
    public List<String> findLabelMatching(byte[] addr) {
      return trie.findLabelMatching(addr);
    }

    @Override
    public int getNodeCount() {
      return trie.getNodeCount();
    }
  }
}
