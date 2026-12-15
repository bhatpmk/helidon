# io.<wbr>helidon.<wbr>data.<wbr>clients.<wbr>jdbc.<wbr>properties.<wbr>jdbc.<wbr>Statement<wbr>Config

## Description

Configuration for data.clients.jdbc.properties.jdbc.statement

## Configuration options


<table>
<thead>
<tr>
<th>Key</th>
<th>Type</th>
<th>Description</th>
</tr>
</thead>
<tbody>
<tr>
<td>
<code>fetch-<wbr>size</code>
</td>
<td>
<code>Integer</code>
</td>
<td>When an ordinary query uses this fetch size, including zero, Helidon calls <code>set<wbr>Poolable(<wbr>false)</code> before applying it, so later executions may require a fresh prepare and clients must disable statement caching if the driver or pool ignores the hint and carries settings over</td>
</tr>
<tr>
<td>
<code>query-<wbr>timeout</code>
</td>
<td>
<code>Duration</code>
</td>
<td>When a JDBC statement uses this query timeout, including zero, Helidon calls <code>set<wbr>Poolable(<wbr>false)</code> before applying it, so later executions may require a fresh prepare and clients must disable statement caching if the driver or pool ignores the hint and carries settings over</td>
</tr>
</tbody>
</table>



## Usages

- <a href="io.helidon.data.clients.jdbc.properties.JdbcConfig.md#statement"><code>data.<wbr>clients.<wbr>jdbc.<wbr>properties.<wbr>jdbc.<wbr>statement</code></a>

---

See the [manifest](manifest.md) for all available types.
