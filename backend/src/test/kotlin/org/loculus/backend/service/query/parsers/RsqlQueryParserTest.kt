package org.loculus.backend.service.query.parsers

import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.`is`
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.loculus.backend.errors.BadRequestException
import org.loculus.backend.types.And
import org.loculus.backend.types.Comparison
import org.loculus.backend.types.MutationComparison
import org.loculus.backend.types.MutationOperator
import org.loculus.backend.types.Operator
import org.loculus.backend.types.Or
import org.loculus.backend.types.SequenceSelector
import org.loculus.backend.types.SequenceType

class RsqlQueryParserTest {
    private val parser = RsqlQueryParser()

    @Test
    fun `parses a single comparison`() {
        assertThat(
            parser.parse("geoLocCountry==Switzerland"),
            `is`(Comparison("geoLocCountry", Operator.EQUAL, listOf("Switzerland"))),
        )
    }

    @Test
    fun `parses and with semicolon and keyword`() {
        val expected = And(
            listOf(
                Comparison("geoLocCountry", Operator.EQUAL, listOf("Switzerland")),
                Comparison("collectionDate", Operator.EQUAL, listOf("2026-01-01")),
            ),
        )

        assertThat(parser.parse("geoLocCountry==Switzerland;collectionDate==2026-01-01"), `is`(expected))
        assertThat(parser.parse("geoLocCountry==Switzerland and collectionDate==2026-01-01"), `is`(expected))
    }

    @Test
    fun `parses or with comma and keyword`() {
        val expected = Or(
            listOf(
                Comparison("geoLocCountry", Operator.EQUAL, listOf("Switzerland")),
                Comparison("geoLocCountry", Operator.EQUAL, listOf("Germany")),
            ),
        )

        assertThat(parser.parse("geoLocCountry==Switzerland,geoLocCountry==Germany"), `is`(expected))
        assertThat(parser.parse("geoLocCountry==Switzerland or geoLocCountry==Germany"), `is`(expected))
    }

    @Test
    fun `parses groupings`() {
        assertThat(
            parser.parse("a==1;(b==2,c==3)"),
            `is`(
                And(
                    listOf(
                        Comparison("a", Operator.EQUAL, listOf("1")),
                        Or(
                            listOf(
                                Comparison("b", Operator.EQUAL, listOf("2")),
                                Comparison("c", Operator.EQUAL, listOf("3")),
                            ),
                        ),
                    ),
                ),
            ),
        )
    }

    @Test
    fun `parses symbol and word forms of comparison operators`() {
        val cases = mapOf(
            "date!=2026-01-01" to Operator.NOT_EQUAL,
            "date<2026-01-01" to Operator.LESS_THAN,
            "date=lt=2026-01-01" to Operator.LESS_THAN,
            "date<=2026-01-01" to Operator.LESS_THAN_OR_EQUAL,
            "date=le=2026-01-01" to Operator.LESS_THAN_OR_EQUAL,
            "date>2026-01-01" to Operator.GREATER_THAN,
            "date=gt=2026-01-01" to Operator.GREATER_THAN,
            "date>=2026-01-01" to Operator.GREATER_THAN_OR_EQUAL,
            "date=ge=2026-01-01" to Operator.GREATER_THAN_OR_EQUAL,
        )

        cases.forEach { (q, operator) ->
            assertThat(q, parser.parse(q), `is`(Comparison("date", operator, listOf("2026-01-01"))))
        }
    }

    @Test
    fun `parses multi-value operators`() {
        assertThat(
            parser.parse("geoLocCountry=in=(Switzerland, Germany)"),
            `is`(Comparison("geoLocCountry", Operator.IN, listOf("Switzerland", "Germany"))),
        )
        assertThat(
            parser.parse("geoLocCountry=out=(Switzerland,Germany)"),
            `is`(Comparison("geoLocCountry", Operator.NOT_IN, listOf("Switzerland", "Germany"))),
        )
    }

    @Test
    fun `parses quoted values`() {
        assertThat(
            parser.parse("geoLocCountry=='South Africa'"),
            `is`(Comparison("geoLocCountry", Operator.EQUAL, listOf("South Africa"))),
        )
    }

    @Test
    fun `parses isnull with true or false`() {
        assertThat(
            parser.parse("country=isnull=true"),
            `is`(Comparison("country", Operator.IS_NULL, emptyList())),
        )
        assertThat(
            parser.parse("country=isnull=false"),
            `is`(Comparison("country", Operator.IS_NOT_NULL, emptyList())),
        )
    }

    @Test
    fun `rejects isnull with a value other than true or false`() {
        listOf("country=isnull=othervalue", "country=isnull=TRUE", "country=isnull=(true,false)").forEach { q ->
            assertThrows<BadRequestException>(q) { parser.parse(q) }
        }
    }

    @Test
    fun `rejects unknown operators`() {
        val exception = assertThrows<BadRequestException> { parser.parse("geoLocCountry=like=Switz") }

        assertThat(exception.message, containsString("=like="))
    }

    @Test
    fun `rejects malformed queries`() {
        listOf("geoLocCountry==", "(a==1", "a==1;", "").forEach { q ->
            assertThrows<BadRequestException>(q) { parser.parse(q) }
        }
    }

    @Test
    fun `parses mutation operators`() {
        val nuc = SequenceSelector(SequenceType.NUCLEOTIDE, segment = null, reference = null, gene = null)
        val aa = SequenceSelector(SequenceType.AMINO_ACID, segment = null, reference = null, gene = "S")
        val mutations = listOf("D614G", "N501Y")

        assertThat(
            parser.parse("nuc=has=A300T"),
            `is`(MutationComparison(nuc, MutationOperator.HAS, listOf("A300T"))),
        )
        assertThat(
            parser.parse("aa[gene:S]=hasall=(D614G,N501Y)"),
            `is`(MutationComparison(aa, MutationOperator.HAS_ALL, mutations)),
        )
        assertThat(
            parser.parse("aa[gene:S]=hasany=(D614G,N501Y)"),
            `is`(MutationComparison(aa, MutationOperator.HAS_ANY, mutations)),
        )
        assertThat(
            parser.parse("aa[gene:S]=hasnone=(D614G,N501Y)"),
            `is`(MutationComparison(aa, MutationOperator.HAS_NONE, mutations)),
        )
    }

    @Test
    fun `parses selector keys in any order`() {
        val expected = MutationComparison(
            SequenceSelector(SequenceType.AMINO_ACID, segment = "M", reference = "ref1", gene = "GPC"),
            MutationOperator.HAS,
            listOf("D614G"),
        )

        assertThat(parser.parse("aa[seg:M][ref:ref1][gene:GPC]=has=D614G"), `is`(expected))
        assertThat(parser.parse("aa[gene:GPC][seg:M][ref:ref1]=has=D614G"), `is`(expected))
    }

    @Test
    fun `parses fields that only start with nuc or aa as metadata`() {
        assertThat(
            parser.parse("nucleotideCount==3"),
            `is`(Comparison("nucleotideCount", Operator.EQUAL, listOf("3"))),
        )
    }

    @Test
    fun `rejects invalid mutation queries`() {
        listOf(
            "aa[gene:S]==D614G",
            "aa=has=D614G",
            "country=has=Switzerland",
            "nuc[gene:S]=has=A300T",
            "nuc[seg:L][seg:M]=has=A300T",
            "nuc[seg:L=has=A300T",
            "nuc[seg]=has=A300T",
            "nuc=has=(A300T,A200G)",
        ).forEach { q ->
            assertThrows<BadRequestException>(q) { parser.parse(q) }
        }
    }
}
