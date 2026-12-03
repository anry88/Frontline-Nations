package com.tggames.frontline.game

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.tggames.frontline.battle.BattleEngine
import com.tggames.frontline.campaign.CampaignService
import com.tggames.frontline.catalog.EquipmentCatalog
import com.tggames.frontline.config.FrontlineProperties
import com.tggames.frontline.feedback.PlayerFeedbackService
import com.tggames.frontline.inventory.InventoryService
import com.tggames.frontline.monetization.StarsPaymentService
import com.tggames.frontline.observability.GameMetrics
import com.tggames.frontline.observability.JourneyEventDetails
import com.tggames.frontline.observability.JourneyEventType
import com.tggames.frontline.observability.PlayerJourney
import com.tggames.frontline.observability.TechnicalOperationTelemetry
import com.tggames.frontline.progression.ForceTierCatalog
import com.tggames.frontline.replay.ReplayDeliveryService
import com.tggames.frontline.telegram.TelegramCallbackQuery
import com.tggames.frontline.telegram.TelegramChat
import com.tggames.frontline.telegram.TelegramClient
import com.tggames.frontline.telegram.TelegramMessage
import com.tggames.frontline.telegram.TelegramUser
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.http.client.MockClientHttpRequest
import org.springframework.test.web.client.ExpectedCount.manyTimes
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestClient
import java.util.UUID

class ArmyRecoveryCallbackTest {
    @Test
    fun `result button opens a current recovery quote after first battle without charging`() {
        val f = Fixture()
        // Obtain the actual primary button emitted by the result presentation, rather than inventing its payload.
        f.click("result:details:${f.battleId}")
        val button = f.messages.last()["reply_markup"]["inline_keyboard"][0][0]["callback_data"].asText()
        f.click(button)

        assertThat(f.recoveryButton()).startsWith("recovery:apply:2:")
        assertThat(f.number("SELECT click_count FROM battle_next_actions")).isEqualTo(1)
        assertThat(f.credits()).isEqualTo(100)
        assertThat(f.events(JourneyEventType.NAVIGATION_ERROR)).isEmpty()
        assertThat(f.events(JourneyEventType.ARMY_VIEWED)).hasSize(1)
    }

    @Test
    fun `old result remains usable after restart and repeated opens do not buy anything`() {
        val f = Fixture()
        repeat(2) {
            f.service = f.newService()
            f.click("result:act:${f.battleId}")
            assertThat(f.recoveryButton()).startsWith("recovery:apply:")
        }
        assertThat(f.credits()).isEqualTo(100)
        assertThat(f.number("SELECT COUNT(*) FROM wallet_transactions")).isZero()
        assertThat(f.number("SELECT click_count FROM battle_next_actions")).isEqualTo(2)
    }

    @Test
    fun `expired Telegram acknowledgement still opens the owned result recovery screen`() {
        val f = Fixture()
        f.expireAcknowledgement = true
        f.click("result:act:${f.battleId}")

        assertThat(f.recoveryButton()).startsWith("recovery:apply:")
        assertThat(f.events(JourneyEventType.CALLBACK_ACK_EXPIRED).single().reason).isEqualTo("post_battle")
        assertThat(f.events(JourneyEventType.NAVIGATION_ERROR)).isEmpty()
        assertThat(f.credits()).isEqualTo(100)
    }

    @Test
    fun `expired acknowledgement of a purchase only refreshes the quote and never executes it`() {
        val f = Fixture()
        f.click("nav:army")
        val confirmation = f.recoveryButton()
        f.expireAcknowledgement = true
        f.click(confirmation)

        assertThat(f.credits()).isEqualTo(100)
        assertThat(f.number("SELECT COUNT(*) FROM wallet_transactions")).isZero()
        assertThat(f.recoveryButton()).isEqualTo(confirmation)
        assertThat(f.events(JourneyEventType.NAVIGATION_ERROR).single().referenceId).isEqualTo("query_expired")
    }

    @Test
    fun `obsolete onboarding and unknown callbacks lead directly to the live recovery plan`() {
        listOf("first:start:1:1", "obsolete:restore").forEach { oldButton ->
            val f = Fixture()
            f.click(oldButton)

            assertThat(f.recoveryButton()).startsWith("recovery:apply:")
            assertThat(f.events(JourneyEventType.NAVIGATION_ERROR).single().reason).isEqualTo("army_recovery")
            assertThat(f.events(JourneyEventType.ARMY_VIEWED)).hasSize(1)
            assertThat(f.credits()).isEqualTo(100)
        }
    }

    @Test
    fun `changed group version or quote signature cannot charge and returns a fresh plan`() {
        listOf(true, false).forEach { changeVersion ->
            val f = Fixture()
            f.click("nav:army")
            val quote = f.recoveryButton()
            if (changeVersion) f.jdbc.sql("UPDATE battle_groups SET version = version + 1").update()
            val oldConfirmation = if (changeVersion) quote else quote.substringBeforeLast(':') + ":000000000000"
            f.click(oldConfirmation)

            assertThat(f.credits()).isEqualTo(100)
            assertThat(f.number("SELECT COUNT(*) FROM wallet_transactions")).isZero()
            assertThat(f.recoveryButton()).isNotEqualTo(oldConfirmation)
        }
    }

    @Test
    fun `repeated confirmation purchases and assigns the missing units exactly once`() {
        val f = Fixture()
        f.click("nav:army")
        val confirmation = f.recoveryButton()
        f.click(confirmation)
        val balanceAfterFirst = f.credits()
        val unitsAfterFirst = f.number("SELECT COUNT(*) FROM player_units")
        f.click(confirmation)

        assertThat(balanceAfterFirst).isLessThan(100)
        assertThat(f.credits()).isEqualTo(balanceAfterFirst)
        assertThat(f.number("SELECT COUNT(*) FROM player_units")).isEqualTo(unitsAfterFirst)
        assertThat(f.number("SELECT COUNT(*) FROM wallet_transactions")).isEqualTo(1)
        assertThat(f.events(JourneyEventType.ARMY_RECOVERY_COMPLETED)).hasSize(1)
        val army = f.inventory.army(1)
        assertThat(army.activeGroup.units.sumOf { f.catalog.require(it.code).cpCost }).isEqualTo(10)
    }

    @Test
    fun `foreign result cannot open its details or record a click for the requesting player`() {
        listOf("act", "details").forEach { action ->
            val f = Fixture()
            f.jdbc.sql("UPDATE battle_next_actions SET player_telegram_id = 2").update()
            f.click("result:$action:${f.battleId}")

            assertThat(f.recoveryButton()).startsWith("recovery:apply:")
            assertThat(f.number("SELECT click_count FROM battle_next_actions")).isZero()
            assertThat(f.number("SELECT details_open_count FROM battle_next_actions")).isZero()
            assertThat(f.messages.map { it["text"].asText() }).doesNotContain("Saved battle details")
        }
    }

    @Test
    fun `weekly reservation invalidates a displayed recovery confirmation without charging`() {
        val f = Fixture()
        f.click("nav:army")
        val confirmation = f.recoveryButton()
        f.jdbc.sql("UPDATE player_units SET reserved_week_key = 'test-week'").update()
        f.click(confirmation)

        assertThat(f.credits()).isEqualTo(100)
        assertThat(f.number("SELECT COUNT(*) FROM wallet_transactions")).isZero()
        assertThat(f.messages.last()["reply_markup"]["inline_keyboard"].flatMap { it.toList() }
            .map { it["callback_data"].asText() }).noneMatch { it.startsWith("recovery:apply:") }
    }

    private class Fixture {
        val mapper = jacksonObjectMapper()
        val catalog = EquipmentCatalog(mapper)
        val dataSource = DriverManagerDataSource("jdbc:h2:mem:${UUID.randomUUID()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "")
        val jdbc = JdbcClient.create(dataSource)
        val transaction = TransactionTemplate(DataSourceTransactionManager(dataSource))
        val inventory = InventoryService(jdbc, catalog)
        val journey = mock(PlayerJourney::class.java)
        val battleId: UUID = UUID.randomUUID()
        val groupId: UUID = UUID.randomUUID()
        val messages = mutableListOf<JsonNode>()
        var expireAcknowledgement = false
        val restBuilder = RestClient.builder().baseUrl("https://telegram.invalid")
        val server = MockRestServiceServer.bindTo(restBuilder).ignoreExpectOrder(true).build()
        val properties = FrontlineProperties(telegram = FrontlineProperties.Telegram(botToken = "test"))
        val telegram = TelegramClient(restBuilder.build(), properties)
        var service: GameService

        init {
            listOf(
                """CREATE TABLE players (
                    telegram_id BIGINT PRIMARY KEY, first_name VARCHAR DEFAULT 'Test', nickname VARCHAR,
                    pending_nickname VARCHAR, language VARCHAR DEFAULT 'en', telegram_language VARCHAR,
                    alliance_code VARCHAR DEFAULT 'GB', commander_level INT DEFAULT 1, xp BIGINT DEFAULT 0,
                    credits BIGINT DEFAULT 100, materials BIGINT DEFAULT 100, command_capacity INT DEFAULT 10,
                    battle_offer_version BIGINT DEFAULT 2, victories INT DEFAULT 1, defeats INT DEFAULT 0,
                    current_streak INT DEFAULT 1, best_streak INT DEFAULT 1, daily_reward_streak INT DEFAULT 0,
                    daily_reward_last_claim DATE, daily_reward_claims BIGINT DEFAULT 0, onboarding_variant VARCHAR DEFAULT 'guided_v1',
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)""",
                """CREATE TABLE player_units (
                    id UUID PRIMARY KEY, player_telegram_id BIGINT, unit_code VARCHAR, level INT DEFAULT 1,
                    durability INT DEFAULT 100, origin VARCHAR, reserved_week_key VARCHAR,
                    destroyed_at TIMESTAMP, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)""",
                """CREATE TABLE battle_groups (
                    id UUID PRIMARY KEY, player_telegram_id BIGINT, preset_no INT, name VARCHAR, active BOOLEAN,
                    version INT, updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)""",
                "CREATE TABLE battle_group_units (group_id UUID, player_unit_id UUID UNIQUE, slot_no INT, UNIQUE(group_id,slot_no))",
                """CREATE TABLE battle_next_actions (
                    battle_id UUID PRIMARY KEY, player_telegram_id BIGINT, action VARCHAR, details_text VARCHAR,
                    clicked_at TIMESTAMP, click_count INT DEFAULT 0, last_click_result VARCHAR, completed_at TIMESTAMP,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, details_opened_at TIMESTAMP, details_open_count INT DEFAULT 0)""",
                """CREATE TABLE equipment_transactions (
                    id UUID PRIMARY KEY, player_telegram_id BIGINT, player_unit_id UUID, action VARCHAR,
                    credits_delta BIGINT, materials_delta BIGINT, level_before INT, level_after INT)""",
                "CREATE TABLE wallet_transactions (player_telegram_id BIGINT, resource_type VARCHAR, delta BIGINT, reason VARCHAR, reference_id UUID)",
                """CREATE TABLE first_mission_recommendations (
                    player_telegram_id BIGINT, recommendation_version INT, onboarding_variant VARCHAR, offer_version BIGINT,
                    offer_slot INT, preset_no INT, group_version INT, entry_id VARCHAR, objective_id VARCHAR, tactic VARCHAR,
                    accepted_battle_id UUID)""",
            ).forEach { jdbc.sql(it).update() }
            jdbc.sql("INSERT INTO players(telegram_id) VALUES (1)").update()
            jdbc.sql("INSERT INTO first_mission_recommendations VALUES (1,1,'guided_v1',1,0,1,1,'entry','objective','maneuver',:id)")
                .param("id", battleId).update()
            jdbc.sql("INSERT INTO battle_groups VALUES (:id,1,1,'Active',TRUE,2,CURRENT_TIMESTAMP)").param("id", groupId).update()
            val survivor = UUID.randomUUID()
            jdbc.sql("INSERT INTO player_units(id,player_telegram_id,unit_code,origin) VALUES (:id,1,'MBT','STARTER')").param("id", survivor).update()
            jdbc.sql("INSERT INTO battle_group_units VALUES (:groupId,:unitId,1)").param("groupId", groupId).param("unitId", survivor).update()
            jdbc.sql("INSERT INTO battle_next_actions(battle_id,player_telegram_id,action,details_text) VALUES (:id,1,'restore_group','Saved battle details')")
                .param("id", battleId).update()
            server.expect(manyTimes(), requestTo("https://telegram.invalid/answerCallbackQuery")).andRespond { request ->
                if (expireAcknowledgement) {
                    withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                        .body("""{"ok":false,"description":"Bad Request: query is too old and response timeout expired or query ID is invalid"}""")
                        .createResponse(request)
                } else withSuccess("""{"ok":true,"result":true}""", MediaType.APPLICATION_JSON).createResponse(request)
            }
            server.expect(manyTimes(), requestTo("https://telegram.invalid/sendMessage")).andRespond { request ->
                messages.add(mapper.readTree((request as MockClientHttpRequest).bodyAsString))
                withSuccess("""{"ok":true,"result":{}}""", MediaType.APPLICATION_JSON).createResponse(request)
            }
            service = newService()
        }

        fun newService() = GameService(
            jdbc, telegram, mock(BattleEngine::class.java), properties, mapper, mock(CampaignService::class.java),
            mock(NicknamePolicy::class.java), inventory, catalog, ForceTierCatalog(mapper),
            mock(ReplayDeliveryService::class.java), mock(RankingService::class.java), mock(StarsPaymentService::class.java),
            mock(GameMetrics::class.java), journey, mock(TechnicalOperationTelemetry::class.java), mock(PlayerFeedbackService::class.java),
        )

        fun click(data: String) = transaction.executeWithoutResult {
            service.handleCallback(TelegramCallbackQuery("query", TelegramUser(1, "Test"), TelegramMessage(1, chat = TelegramChat(1, "private")), data))
        }

        fun recoveryButton(): String = messages.last()["reply_markup"]["inline_keyboard"].flatMap { it.toList() }
            .map { it["callback_data"].asText() }.first { it.startsWith("recovery:apply:") }

        fun number(sql: String): Long = jdbc.sql(sql).query(Long::class.java).single()
        fun credits() = number("SELECT credits FROM players WHERE telegram_id = 1")
        fun events(type: JourneyEventType): List<JourneyEventDetails> = mockingDetails(journey).invocations
            .filter { it.method.name == "record" && it.arguments[1] == type }
            .map { it.arguments[2] as JourneyEventDetails }
    }
}
